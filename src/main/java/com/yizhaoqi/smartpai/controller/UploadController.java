package com.yizhaoqi.smartpai.controller;

import com.yizhaoqi.smartpai.config.KafkaConfig;
import com.yizhaoqi.smartpai.model.FileProcessingTask;
import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import com.yizhaoqi.smartpai.service.FileTypeValidationService;
import com.yizhaoqi.smartpai.service.ParseService;
import com.yizhaoqi.smartpai.service.UploadService;
import com.yizhaoqi.smartpai.service.UserService;
import com.yizhaoqi.smartpai.service.VectorizationService;
import com.yizhaoqi.smartpai.utils.LogUtils;
import io.minio.GetObjectArgs;
import io.minio.MinioClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.transaction.annotation.Transactional;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@RestController
@RequestMapping("/api/v1/upload")
public class UploadController {

    @Autowired
    private UploadService uploadService;

    @Autowired(required = false)
    private KafkaTemplate<String, Object> kafkaTemplate;

    @Autowired(required = false)
    private KafkaConfig kafkaConfig;

    @Autowired
    private UserService userService;
    
    @Autowired
    private UserRepository userRepository;
    
    @Autowired
    private FileUploadRepository fileUploadRepository;
    
    @Autowired
    private FileTypeValidationService fileTypeValidationService;

    @Autowired
    private ParseService parseService;

    @Autowired
    private VectorizationService vectorizationService;

    @Autowired
    private MinioClient minioClient;

    @Autowired
    private String minioPublicUrl;

    public UploadController(UploadService uploadService) {
        this.uploadService = uploadService;
    }

    /**
     * 上传文件分片接口
     *
     * @param fileMd5 文件的MD5值，用于唯一标识文件
     * @param chunkIndex 分片索引，表示当前分片的位置-用于记录当前分片在原始文件中的顺序
     * @param totalSize 文件总大小
     * @param fileName 文件名
     * @param totalChunks 总分片数量
     * @param orgTag 组织标签，如果未指定则使用用户的主组织标签
     * @param isPublic 是否公开，默认为false
     * @param file 分片文件对象
     * @return 返回包含已上传分片和上传进度的响应
     * @throws IOException 当文件读写发生错误时抛出
     */
    @PostMapping("/chunk")
    public ResponseEntity<Map<String, Object>> uploadChunk(
            @RequestParam("fileMd5") String fileMd5,
            @RequestParam("chunkIndex") int chunkIndex,
            @RequestParam("totalSize") long totalSize,
            @RequestParam("fileName") String fileName,
            @RequestParam(value = "totalChunks", required = false) Integer totalChunks,
            @RequestParam(value = "orgTag", required = false) String orgTag,
            @RequestParam(value = "isPublic", required = false, defaultValue = "false") String isPublicStr,
            @RequestParam("file") MultipartFile file,
            @RequestAttribute("userId") String userId) throws IOException {
        
        // 解析 isPublic 参数，支持 "public"、"true"、"1" 等多种格式
        boolean isPublic = parseIsPublic(isPublicStr);
        /**
         * 这个方法是用于前端文件上传的
         * 前端对文件进行提前设定好的大小进行分片
         * 同时对文件进行md5文件生成
         * 用于断点续传
         * 保证了文件上传的高容错性
         */
        /**
         * 这个是对这个方法进行性能检测
         * 传入的是文件上传
         */
        LogUtils.PerformanceMonitor monitor = LogUtils.startPerformanceMonitor("UPLOAD_CHUNK");
        try {
            // 文件类型验证（仅在第一个分片时进行验证）
            if (chunkIndex == 0) {
                /**
                 * 这个是获取文件的类型，及对应的文件具体描述
                 */
                FileTypeValidationService.FileTypeValidationResult validationResult = 
                    fileTypeValidationService.validateFileType(fileName);
                /**
                 * 日志存储
                 */
                // 记录文件类型验证结果
                LogUtils.logBusiness("UPLOAD_CHUNK", userId, "文件类型验证结果: fileName=%s, valid=%s, fileType=%s, message=%s", 
                        fileName, validationResult.isValid(), validationResult.getFileType(), validationResult.getMessage());

                /**
                 * 这个是判断传入的文件类型是否是系统支持的类型
                 * 只有当isValid为TRUE时才表示这个类型时系统支持的类型
                 */
                if (!validationResult.isValid()) {
                    LogUtils.logBusinessError("UPLOAD_CHUNK", userId, "文件类型验证失败: fileName=%s, fileType=%s", 
                            new RuntimeException(validationResult.getMessage()), fileName, validationResult.getFileType());
                    monitor.end("文件类型验证失败: " + validationResult.getMessage());

                    /**
                     * 这个是将异常直接放回到前端，告诉前端
                     * 这个文件的类型，系统是不支持的
                     */
                    Map<String, Object> errorResponse = new HashMap<>();
                    errorResponse.put("code", HttpStatus.BAD_REQUEST.value());
                    errorResponse.put("message", validationResult.getMessage());
                    errorResponse.put("fileType", validationResult.getFileType());
                    errorResponse.put("supportedTypes", fileTypeValidationService.getSupportedFileTypes());
                    return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(errorResponse);
                }
            }

            /**
             * 这个是通过文件的名字
             * 获取文件的类型
             */
            String fileType = getFileType(fileName);
            /**
             * 读取请求头中的 Content-Type 信息
             * 比如：text/plain，application/pdf
             */
            String contentType = file.getContentType();
            
            LogUtils.logBusiness("UPLOAD_CHUNK", userId, "接收到分片上传请求: fileMd5=%s, chunkIndex=%d, fileName=%s, fileType=%s, contentType=%s, fileSize=%d, totalSize=%d, orgTag=%s, isPublic=%s", 
                    fileMd5, chunkIndex, fileName, fileType, contentType, file.getSize(), totalSize, orgTag, isPublic);

            /**
             * 这里是获取用户指定的文件空间
             * 就是表示只对应标签的用户才能使用这个文件
             * 组织标签功能已移除
             */
            // 组织标签功能已移除，设置orgTag为null
            orgTag = null;
            
            /**
             * 日志打印
             */
            LogUtils.logFileOperation(userId, "UPLOAD_CHUNK", fileName, fileMd5, "PROCESSING");
            /**
             * 这个是进行分片上传的，同时同步redis和数据库和MInio的数据
             */
            //上传分片：完成后更新Redis状态与数据库记录
            uploadService.uploadChunk(fileMd5, chunkIndex, totalSize, fileName, file, orgTag, isPublic, userId);

            /**
             * 这里是找出已经上传的分片
             */
            List<Integer> uploadedChunks = uploadService.getUploadedChunks(fileMd5, userId);
            /**
             * 获取总片数
             */
            int actualTotalChunks = uploadService.getTotalChunks(fileMd5, userId);
            /**
             * 计算上传的进度
             * 通过已经上传的比上总片数
             */
            double progress = calculateProgress(uploadedChunks, actualTotalChunks);
            
            LogUtils.logBusiness("UPLOAD_CHUNK", userId, "分片上传成功: fileMd5=%s, fileName=%s, fileType=%s, chunkIndex=%d, 进度=%.2f%%", 
                    fileMd5, fileName, fileType, chunkIndex, progress);
            monitor.end("分片上传成功");

            /**
             * 这里是封装响应给前端
             */
            // 构建数据对象
            Map<String, Object> data = new HashMap<>();
            data.put("uploaded", uploadedChunks);
            data.put("progress", progress);
            
            // 构建统一响应格式
            Map<String, Object> response = new HashMap<>();
            response.put("code", 200);
            response.put("message", "分片上传成功");
            response.put("data", data);
            
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            String fileType = getFileType(fileName);
            LogUtils.logBusinessError("UPLOAD_CHUNK", userId, "分片上传失败: fileMd5=%s, fileName=%s, fileType=%s, chunkIndex=%d", e, fileMd5, fileName, fileType, chunkIndex);
            monitor.end("分片上传失败: " + e.getMessage());
            Map<String, Object> errorResponse = new HashMap<>();
            errorResponse.put("code", HttpStatus.INTERNAL_SERVER_ERROR.value());
            errorResponse.put("message", "分片上传失败: " + e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(errorResponse);
        }
    }

    /**
     * 获取文件上传状态接口
     *
     * @param fileMd5 文件的MD5值，用于唯一标识文件
     * @return 返回包含已上传分片和上传进度的响应
     */
    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> getUploadStatus(@RequestParam("file_md5") String fileMd5, @RequestAttribute("userId") String userId) {
        /**
         * 这个同样是获取性能的方法
         * 传入的是对应的方法操作
         */
        LogUtils.PerformanceMonitor monitor = LogUtils.startPerformanceMonitor("GET_UPLOAD_STATUS");
        try {
            // 获取文件信息
            String fileName = "unknown";
            String fileType = "unknown";
            try {
                /**
                 * 这个方法是查询文件上传表中是否有这个文件
                 */
                Optional<FileUpload> fileUpload = fileUploadRepository.findByFileMd5(fileMd5);
                /**
                 * 如果有这个文件直接获取到这个文件的文件名字和文件类型
                 */
                if (fileUpload.isPresent()) {
                    fileName = fileUpload.get().getFileName();
                    fileType = getFileType(fileName);
                }
            } catch (Exception e) {
                // 获取文件信息失败不影响状态查询，继续处理
                LogUtils.logBusiness("GET_UPLOAD_STATUS", "system", "获取文件信息失败，使用默认值: fileMd5=%s, 错误=%s", fileMd5, e.getMessage());
            }
            /**
             * 日志记录
             */
            LogUtils.logBusiness("GET_UPLOAD_STATUS", "system", "获取文件上传状态: fileMd5=%s, fileName=%s, fileType=%s", fileMd5, fileName, fileType);

            /**
             * 这个是获取到文件的分片信息
             * 注意
             * 这个是通过redis的位图进行获取已经上传完成的分片信息
             */
            List<Integer> uploadedChunks = uploadService.getUploadedChunks(fileMd5, userId);
            /**
             * 这个是获取到文件的总的分片
             * 包括上传完成和没有上传完成的
             */
            int totalChunks = uploadService.getTotalChunks(fileMd5, userId);
            /**
             * 计算完成比例
             */
            double progress = calculateProgress(uploadedChunks, totalChunks);

            /**
             * 记录日志
             * 同时统计性能时间
             */
            LogUtils.logBusiness("GET_UPLOAD_STATUS", "system", "文件上传状态: fileMd5=%s, fileName=%s, fileType=%s, 已上传=%d/%d, 进度=%.2f%%", 
                    fileMd5, fileName, fileType, uploadedChunks.size(), totalChunks, progress);
            monitor.end("获取上传状态成功");

            /**
             * 构建信息发送给前端
             */
            // 构建数据对象
            Map<String, Object> data = new HashMap<>();
            data.put("uploaded", uploadedChunks);
            data.put("progress", progress);
            data.put("fileName", fileName);
            data.put("fileType", fileType);
            
            // 构建统一响应格式
            Map<String, Object> response = new HashMap<>();
            response.put("code", 200);
            response.put("message", "获取上传状态成功");
            response.put("data", data);
            
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            /**
             * 出现的异常也发送给前端
             */
            LogUtils.logBusinessError("GET_UPLOAD_STATUS", "system", "获取文件上传状态失败: fileMd5=%s", e, fileMd5);
            monitor.end("获取上传状态失败: " + e.getMessage());
            Map<String, Object> errorResponse = new HashMap<>();
            errorResponse.put("code", HttpStatus.INTERNAL_SERVER_ERROR.value());
            errorResponse.put("message", "获取上传状态失败: " + e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(errorResponse);
        }
    }

    /**
     * 合并文件分片接口
     *
     * @param request 包含文件MD5和文件名的请求体
     * @param userId 当前用户ID
     * @return 返回包含合并后文件访问URL的响应
     */
    @PostMapping("/merge")
    public ResponseEntity<Map<String, Object>> mergeFile(
            @RequestBody MergeRequest request,
            @RequestAttribute("userId") String userId) {
        /**
         * 这个方法是通过验证已经上传完成的文件分片和总分片的比较
         * 来判断是不是需要进行文件分片合并
         * 如何是相等的
         * 就会调用server的方法将文件分片进行合并
         * 同时提供一个url供前端进行访问并通过Kafka进行消息发送
         * 如果不相同就不发送消息
         */
        /**
         * 同样，这个也是一个性能的监控函数
         *
         */
        LogUtils.PerformanceMonitor monitor = LogUtils.startPerformanceMonitor("MERGE_FILE");
        try {
            /**
             * 这个是通过前端放回的文件名字获取文件的类型
             */
            String fileType = getFileType(request.fileName());
            /**
             * 日志记录
             */
            LogUtils.logBusiness("MERGE_FILE", userId, "接收到合并文件请求: fileMd5=%s, fileName=%s, fileType=%s", 
                    request.fileMd5(), request.fileName(), fileType);
            /**
             * 这个是先查询数据库
             * 看看数据库中有没有这个文件信息
             * 如果有标识文件可以进行下一步操作
             */
            // 检查文件完整性和权限
            LogUtils.logBusiness("MERGE_FILE", userId, "检查文件记录和权限: fileMd5=%s, fileName=%s", request.fileMd5(), request.fileName());
            FileUpload fileUpload = fileUploadRepository.findByFileMd5AndUserId(request.fileMd5(), userId)
                    .orElseThrow(() -> {
                        LogUtils.logUserOperation(userId, "MERGE_FILE", request.fileMd5(), "FAILED_FILE_NOT_FOUND");
                        return new RuntimeException("文件记录不存在");
                    });

            /**
             * 这个是权限判断
             * 通过前端传来的用户Id和数据库中的用户Id进行比较
             * 如果相同才能进行文件合并操作
             */
            // 确保用户有权限操作该文件
            if (!fileUpload.getUserId().equals(userId)) {
                /**
                 * 如何两个UserId不同，
                 * 标识不能进行文件合并
                 * 直接放回前端同时结束代码
                 */
                LogUtils.logUserOperation(userId, "MERGE_FILE", request.fileMd5(), "FAILED_PERMISSION_DENIED");
                LogUtils.logBusiness("MERGE_FILE", userId, "权限验证失败: 尝试合并不属于自己的文件, fileMd5=%s, fileName=%s, 实际所有者=%s", 
                        request.fileMd5(), request.fileName(), fileUpload.getUserId());
                monitor.end("合并失败：权限不足");
                Map<String, Object> errorResponse = new HashMap<>();
                errorResponse.put("code", HttpStatus.FORBIDDEN.value());
                errorResponse.put("message", "没有权限操作此文件");
                return ResponseEntity.status(HttpStatus.FORBIDDEN).body(errorResponse);
            }

            /**
             * 这个是记录日志
             */
            LogUtils.logBusiness("MERGE_FILE", userId, "权限验证通过，开始合并文件: fileMd5=%s, fileName=%s, fileType=%s", request.fileMd5(), request.fileName(), fileType);

            if (fileUpload.getStatus() == 1) {
                LogUtils.logBusiness("MERGE_FILE", userId, "文件已合并完成，跳过重复合并: fileMd5=%s, fileName=%s, status=%d", 
                        request.fileMd5(), request.fileName(), fileUpload.getStatus());
                String mergedPath = "merged/" + request.fileName();
                String objectUrl = minioPublicUrl + "/uploads/" + mergedPath;
                
                Map<String, Object> data = new HashMap<>();
                data.put("object_url", objectUrl);
                
                Map<String, Object> response = new HashMap<>();
                response.put("code", 200);
                response.put("message", "文件已存在，无需重复上传");
                response.put("data", data);
                
                LogUtils.logUserOperation(userId, "MERGE_FILE", request.fileMd5(), "SKIPPED_ALREADY_MERGED");
                monitor.end("文件已合并，跳过");
                return ResponseEntity.ok(response);
            }

            List<Integer> uploadedChunks = uploadService.getUploadedChunks(request.fileMd5(), userId);
            int totalChunks = uploadService.getTotalChunks(request.fileMd5(), userId);
            LogUtils.logBusiness("MERGE_FILE", userId, "分片上传状态: fileMd5=%s, fileName=%s, 已上传=%d/%d", 
                    request.fileMd5(), request.fileName(), uploadedChunks.size(), totalChunks);

            if (uploadedChunks.size() < totalChunks) {
                LogUtils.logUserOperation(userId, "MERGE_FILE", request.fileMd5(), "FAILED_INCOMPLETE_CHUNKS");
                monitor.end("合并失败：分片未全部上传");
                Map<String, Object> errorResponse = new HashMap<>();
                errorResponse.put("code", HttpStatus.BAD_REQUEST.value());
                errorResponse.put("message", "文件分片未全部上传，无法合并");
                return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(errorResponse);
            }

            /**
             * 进行文件分片文件的合并
             * 同时放回一个url供前端进行访问
             */
            // 合并文件
            LogUtils.logBusiness("MERGE_FILE", userId, "开始合并文件分片: fileMd5=%s, fileName=%s, fileType=%s, 分片数量=%d", request.fileMd5(), request.fileName(), fileType, totalChunks);
            /**
             * 调用service进行文件合并
             */
            String objectUrl = uploadService.mergeChunks(request.fileMd5(), request.fileName(), userId);
            LogUtils.logFileOperation(userId, "MERGE", request.fileName(), request.fileMd5(), "SUCCESS");

            /**
             * 这个是发送到kafka
             * 如果文件合并后，程序直接在当前接口里去处理文件（比如压缩 1GB 的文件），前端会一直转圈等待直到超时。 通过 Kafka，实现了解耦和异步处理：
             * 前端无需等待：合并一完成，消息发给 Kafka，接口直接返回“成功”，用户体验极佳。
             * 削峰填谷：如果瞬间有 1000 人合并文件，后端服务器不会崩溃，任务会堆积在 Kafka 中，由后端的消费服务慢慢消化。
             */
            // 发送任务到 Kafka，包含完整的权限信息
            LogUtils.logBusiness("MERGE_FILE", userId, "创建文件处理任务: fileMd5=%s, fileName=%s, fileType=%s, orgTag=%s, isPublic=%s", 
                    request.fileMd5(), request.fileName(), fileType, fileUpload.getOrgTag(), fileUpload.isPublic());

            /**
             * 构建一个任务
             * 用于发送到kafka
             */
            FileProcessingTask task = new FileProcessingTask(
                    request.fileMd5(),
                    objectUrl,
                    request.fileName(),
                    fileUpload.getUserId(),
                    fileUpload.getOrgTag(),
                    fileUpload.isPublic()
            );

            /**
             * 日志记录
             * 只有在 Kafka 启用时才发送
             */
            if (kafkaTemplate != null && kafkaConfig != null) {
                LogUtils.logBusiness("MERGE_FILE", userId, "发送文件处理任务到Kafka(事务): topic=%s, fileMd5=%s, fileName=%s", 
                        kafkaConfig.getFileProcessingTopic(), request.fileMd5(), request.fileName());

                kafkaTemplate.send(kafkaConfig.getFileProcessingTopic(), task);
                LogUtils.logBusiness("MERGE_FILE", userId, "文件处理任务已发送: fileMd5=%s, fileName=%s, fileType=%s", request.fileMd5(), request.fileName(), fileType);
            } else {
                LogUtils.logBusiness("MERGE_FILE", userId, "Kafka未启用，使用同步向量化处理: fileMd5=%s, fileName=%s", request.fileMd5(), request.fileName());
                
                try (InputStream fileStream = downloadFileFromStorage(objectUrl)) {
                    if (fileStream == null) {
                        throw new IOException("无法下载文件流");
                    }
                    
                    InputStream bufferedStream = fileStream;
                    if (!fileStream.markSupported()) {
                        bufferedStream = new BufferedInputStream(fileStream);
                    }
                    
                    parseService.parseAndSave(request.fileMd5(), bufferedStream, 
                            fileUpload.getUserId(), fileUpload.getOrgTag(), fileUpload.isPublic());
                    LogUtils.logBusiness("MERGE_FILE", userId, "文件解析完成: fileMd5=%s", request.fileMd5());
                    
                    vectorizationService.vectorize(request.fileMd5(), 
                            request.fileName(),
                            fileUpload.getUserId(), fileUpload.getOrgTag(), fileUpload.isPublic());
                    LogUtils.logBusiness("MERGE_FILE", userId, "向量化完成: fileMd5=%s", request.fileMd5());
                } catch (Exception e) {
                    LogUtils.logBusinessError("MERGE_FILE", userId, "同步向量化失败: fileMd5=%s", e, request.fileMd5());
                }
            }

            /**
             * 这里是封装响应
             */
            // 构建数据对象
            Map<String, Object> data = new HashMap<>();
            data.put("object_url", objectUrl);
            
            // 构建统一响应格式
            Map<String, Object> response = new HashMap<>();
            response.put("code", 200);
            response.put("message", "文件合并成功，任务已发送到 Kafka");
            response.put("data", data);
            
            LogUtils.logUserOperation(userId, "MERGE_FILE", request.fileMd5(), "SUCCESS");
            monitor.end("文件合并成功");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            String fileType = getFileType(request.fileName());
            LogUtils.logBusinessError("MERGE_FILE", userId, "文件合并失败: fileMd5=%s, fileName=%s, fileType=%s", e, 
                    request.fileMd5(), request.fileName(), fileType);
            monitor.end("文件合并失败: " + e.getMessage());
            Map<String, Object> errorResponse = new HashMap<>();
            errorResponse.put("code", HttpStatus.INTERNAL_SERVER_ERROR.value());
            errorResponse.put("message", "文件合并失败: " + e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(errorResponse);
        }
    }

    /**
     * 计算上传进度
     *
     * @param uploadedChunks 已上传的分片列表
     * @param totalChunks 总分片数量
     * @return 返回上传进度的百分比
     */
    private double calculateProgress(List<Integer> uploadedChunks, int totalChunks) {
        /**
         * 这个就是计算文件的上传进度
         * 就是简单的计算
         */
        if (totalChunks == 0) {
            LogUtils.logBusiness("CALCULATE_PROGRESS", "system", "计算上传进度时总分片数为0");
            return 0.0;
        }
        return (double) uploadedChunks.size() / totalChunks * 100;
    }

    /**
     * 合并请求的辅助类，包含文件的MD5值和文件名
     */
    public record MergeRequest(String fileMd5, String fileName) {}

    /**
     * 获取支持的文件类型列表接口
     *
     * @return 返回支持的文件类型信息
     */
    @GetMapping("/supported-types")
    public ResponseEntity<Map<String, Object>> getSupportedFileTypes() {
        LogUtils.PerformanceMonitor monitor = LogUtils.startPerformanceMonitor("GET_SUPPORTED_TYPES");
        try {
            LogUtils.logBusiness("GET_SUPPORTED_TYPES", "system", "获取支持的文件类型列表");

            /**
             * 这个是获取可以上传的文件类型
             */
            Set<String> supportedTypes = fileTypeValidationService.getSupportedFileTypes();
            Set<String> supportedExtensions = fileTypeValidationService.getSupportedExtensions();

            /**
             * 将获取到的文件类型发送给前端
             * 这里做了统一包装
             */
            // 构建数据对象
            Map<String, Object> data = new HashMap<>();
            data.put("supportedTypes", supportedTypes);
            data.put("supportedExtensions", supportedExtensions);
            data.put("description", "系统支持的文档类型文件，这些文件可以被解析并进行向量化处理");
            
            // 构建统一响应格式
            Map<String, Object> response = new HashMap<>();
            response.put("code", 200);
            response.put("message", "获取支持的文件类型成功");
            response.put("data", data);
            
            LogUtils.logBusiness("GET_SUPPORTED_TYPES", "system", "成功返回支持的文件类型: 类型数量=%d, 扩展名数量=%d", 
                    supportedTypes.size(), supportedExtensions.size());
            monitor.end("获取支持的文件类型成功");
            
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            LogUtils.logBusinessError("GET_SUPPORTED_TYPES", "system", "获取支持的文件类型失败", e);
            monitor.end("获取支持的文件类型失败: " + e.getMessage());
            Map<String, Object> errorResponse = new HashMap<>();
            errorResponse.put("code", HttpStatus.INTERNAL_SERVER_ERROR.value());
            errorResponse.put("message", "获取支持的文件类型失败: " + e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(errorResponse);
        }
    }

    /**
     * 获取用户未完成的上传任务列表
     *
     * @param userId 当前用户ID
     * @return 返回未完成的上传任务列表
     */
    @GetMapping("/pending-tasks")
    public ResponseEntity<Map<String, Object>> getPendingTasks(@RequestAttribute("userId") String userId) {
        LogUtils.PerformanceMonitor monitor = LogUtils.startPerformanceMonitor("GET_PENDING_TASKS");
        try {
            LogUtils.logBusiness("GET_PENDING_TASKS", userId, "获取用户未完成的上传任务列表");

            List<FileUpload> pendingFiles = fileUploadRepository.findByUserIdAndStatus(userId, 0);

            List<Map<String, Object>> tasks = new ArrayList<>();
            for (FileUpload file : pendingFiles) {
                List<Integer> uploadedChunks = uploadService.getUploadedChunks(file.getFileMd5(), userId);
                int totalChunks = uploadService.getTotalChunks(file.getFileMd5(), userId);
                double progress = calculateProgress(uploadedChunks, totalChunks);

                Map<String, Object> task = new HashMap<>();
                task.put("fileMd5", file.getFileMd5());
                task.put("fileName", file.getFileName());
                task.put("totalSize", file.getTotalSize());
                task.put("uploadedChunks", uploadedChunks);
                task.put("totalChunks", totalChunks);
                task.put("progress", progress);
                task.put("orgTag", file.getOrgTag());
                task.put("isPublic", file.isPublic());
                task.put("createdAt", file.getCreatedAt());
                tasks.add(task);
            }

            Map<String, Object> data = new HashMap<>();
            data.put("tasks", tasks);
            data.put("total", tasks.size());

            Map<String, Object> response = new HashMap<>();
            response.put("code", 200);
            response.put("message", "获取未完成上传任务成功");
            response.put("data", data);

            LogUtils.logBusiness("GET_PENDING_TASKS", userId, "成功返回未完成上传任务: 数量=%d", tasks.size());
            monitor.end("获取未完成上传任务成功");

            return ResponseEntity.ok(response);
        } catch (Exception e) {
            LogUtils.logBusinessError("GET_PENDING_TASKS", userId, "获取未完成上传任务失败", e);
            monitor.end("获取未完成上传任务失败: " + e.getMessage());
            Map<String, Object> errorResponse = new HashMap<>();
            errorResponse.put("code", HttpStatus.INTERNAL_SERVER_ERROR.value());
            errorResponse.put("message", "获取未完成上传任务失败: " + e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(errorResponse);
        }
    }

    /**
     * 从存储系统下载文件
     *
     * @param filePath 文件路径或 URL
     * @return 文件输入流
     */
    private InputStream downloadFileFromStorage(String filePath) throws IOException {
        LogUtils.logBusiness("DOWNLOAD_FILE", "system", "开始下载文件: %s", filePath);
        
        try {
            File file = new File(filePath);
            if (file.exists()) {
                LogUtils.logBusiness("DOWNLOAD_FILE", "system", "检测到本地文件路径: %s", filePath);
                return new FileInputStream(file);
            }

            if (filePath.startsWith("http://") || filePath.startsWith("https://")) {
                LogUtils.logBusiness("DOWNLOAD_FILE", "system", "检测到远程URL: %s", filePath);
                URL url = new URL(filePath);
                HttpURLConnection connection = (HttpURLConnection) url.openConnection();
                connection.setRequestMethod("GET");
                connection.setConnectTimeout(30000);
                connection.setReadTimeout(180000);
                connection.setRequestProperty("User-Agent", "SmartPAI-FileProcessor/1.0");

                int responseCode = connection.getResponseCode();
                if (responseCode == HttpURLConnection.HTTP_OK) {
                    LogUtils.logBusiness("DOWNLOAD_FILE", "system", "成功连接URL，开始下载...");
                    return connection.getInputStream();
                } else if (responseCode == HttpURLConnection.HTTP_FORBIDDEN) {
                    throw new IOException("访问被拒绝 - 预签名URL可能已过期");
                } else {
                    throw new IOException(String.format("下载文件失败，HTTP响应码: %d", responseCode));
                }
            }

            throw new IllegalArgumentException("不支持的文件路径格式: " + filePath);
        } catch (Exception e) {
            LogUtils.logBusinessError("DOWNLOAD_FILE", "system", "下载文件失败: %s", e, filePath);
            throw new IOException("下载文件失败: " + e.getMessage(), e);
        }
    }

    /**
     * 根据文件名获取文件类型
     *
     * @param fileName 文件名
     * @return 文件类型
     */
    private String getFileType(String fileName) {
        if (fileName == null || fileName.isEmpty()) {
            return "unknown";
        }
        
        int lastDotIndex = fileName.lastIndexOf('.');
        if (lastDotIndex == -1 || lastDotIndex == fileName.length() - 1) {
            return "unknown";
        }
        
        String extension = fileName.substring(lastDotIndex + 1).toLowerCase();
        
        // 根据文件扩展名返回文件类型
        switch (extension) {
            case "pdf":
                return "PDF文档";
            case "doc":
            case "docx":
                return "Word文档";
            case "xls":
            case "xlsx":
                return "Excel表格";
            case "ppt":
            case "pptx":
                return "PowerPoint演示文稿";
            case "txt":
                return "文本文件";
            case "md":
                return "Markdown文档";
            case "jpg":
            case "jpeg":
                return "JPEG图片";
            case "png":
                return "PNG图片";
            case "gif":
                return "GIF图片";
            case "bmp":
                return "BMP图片";
            case "svg":
                return "SVG图片";
            case "mp4":
                return "MP4视频";
            case "avi":
                return "AVI视频";
            case "mov":
                return "MOV视频";
            case "wmv":
                return "WMV视频";
            case "mp3":
                return "MP3音频";
            case "wav":
                return "WAV音频";
            case "flac":
                return "FLAC音频";
            case "zip":
                return "ZIP压缩包";
            case "rar":
                return "RAR压缩包";
            case "7z":
                return "7Z压缩包";
            case "tar":
                return "TAR压缩包";
            case "gz":
                return "GZ压缩包";
            case "json":
                return "JSON文件";
            case "xml":
                return "XML文件";
            case "csv":
                return "CSV文件";
            case "html":
            case "htm":
                return "HTML文件";
            case "css":
                return "CSS文件";
            case "js":
                return "JavaScript文件";
            case "java":
                return "Java源码";
            case "py":
                return "Python源码";
            case "cpp":
            case "c":
                return "C/C++源码";
            case "sql":
                return "SQL文件";
            default:
                return extension.toUpperCase() + "文件";
        }
    }

    /**
     * 手动触发文件处理（解析和向量化）
     * 用于处理之前上传但未索引到ES的文件
     */
    @PostMapping("/process/{fileMd5}")
    public ResponseEntity<Map<String, Object>> processFile(
            @PathVariable("fileMd5") String fileMd5,
            @RequestAttribute("userId") String userId) {
        
        LogUtils.PerformanceMonitor monitor = LogUtils.startPerformanceMonitor("PROCESS_FILE");
        try {
            LogUtils.logBusiness("PROCESS_FILE", userId, "手动触发文件处理: fileMd5=%s", fileMd5);

            // 检查文件记录
            FileUpload fileUpload = fileUploadRepository.findByFileMd5AndUserId(fileMd5, userId)
                    .orElseThrow(() -> new RuntimeException("文件记录不存在"));

            // 检查文件是否已合并
            if (fileUpload.getStatus() != 1) {
                Map<String, Object> errorResponse = new HashMap<>();
                errorResponse.put("code", HttpStatus.BAD_REQUEST.value());
                errorResponse.put("message", "文件尚未合并完成，请先完成上传");
                return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(errorResponse);
            }

            // 构建文件路径
            String mergedPath = "merged/" + fileUpload.getFileName();
            LogUtils.logBusiness("PROCESS_FILE", userId, "开始处理文件: fileMd5=%s, fileName=%s, path=%s", 
                    fileMd5, fileUpload.getFileName(), mergedPath);

            // 异步处理文件
            new Thread(() -> {
                InputStream fileStream = null;
                try {
                    LogUtils.logBusiness("PROCESS_FILE", userId, "异步处理开始: fileMd5=%s", fileMd5);
                    
                    // 从MinIO获取文件流
                    fileStream = minioClient.getObject(
                        GetObjectArgs.builder()
                            .bucket("uploads")
                            .object(mergedPath)
                            .build()
                    );

                    // 转换为可缓存的流
                    if (!fileStream.markSupported()) {
                        fileStream = new BufferedInputStream(fileStream);
                    }

                    // 解析文件
                    LogUtils.logBusiness("PROCESS_FILE", userId, "开始解析文件: fileMd5=%s", fileMd5);
                    parseService.parseAndSave(fileMd5, fileStream, userId, fileUpload.getOrgTag(), fileUpload.isPublic());
                    LogUtils.logBusiness("PROCESS_FILE", userId, "文件解析完成: fileMd5=%s", fileMd5);

                    // 向量化处理
                    LogUtils.logBusiness("PROCESS_FILE", userId, "开始向量化处理: fileMd5=%s", fileMd5);
                    vectorizationService.vectorize(fileMd5, fileUpload.getFileName(), userId, fileUpload.getOrgTag(), fileUpload.isPublic());
                    LogUtils.logBusiness("PROCESS_FILE", userId, "向量化处理完成: fileMd5=%s", fileMd5);

                } catch (Exception e) {
                    LogUtils.logBusinessError("PROCESS_FILE", userId, "文件处理失败: fileMd5=%s", e, fileMd5);
                } finally {
                    if (fileStream != null) {
                        try {
                            fileStream.close();
                        } catch (IOException e) {
                            LogUtils.logBusinessError("PROCESS_FILE", userId, "关闭文件流失败: fileMd5=%s", e, fileMd5);
                        }
                    }
                }
            }).start();

            Map<String, Object> response = new HashMap<>();
            response.put("code", 200);
            response.put("message", "文件处理任务已启动，请稍后在知识库中搜索");
            
            monitor.end("文件处理任务已启动");
            return ResponseEntity.ok(response);
            
        } catch (Exception e) {
            LogUtils.logBusinessError("PROCESS_FILE", userId, "文件处理失败: fileMd5=%s", e, fileMd5);
            monitor.end("文件处理失败: " + e.getMessage());
            
            Map<String, Object> errorResponse = new HashMap<>();
            errorResponse.put("code", HttpStatus.INTERNAL_SERVER_ERROR.value());
            errorResponse.put("message", "文件处理失败: " + e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(errorResponse);
        }
    }

    /**
     * 获取用户所有已完成但未索引的文件列表
     */
    @GetMapping("/unindexed-files")
    public ResponseEntity<Map<String, Object>> getUnindexedFiles(@RequestAttribute("userId") String userId) {
        try {
            // 获取用户已完成的文件（status=1）
            List<FileUpload> completedFiles = fileUploadRepository.findByUserIdAndStatus(userId, 1);
            
            List<Map<String, Object>> fileList = new ArrayList<>();
            for (FileUpload file : completedFiles) {
                Map<String, Object> fileInfo = new HashMap<>();
                fileInfo.put("fileMd5", file.getFileMd5());
                fileInfo.put("fileName", file.getFileName());
                fileInfo.put("totalSize", file.getTotalSize());
                fileInfo.put("orgTag", file.getOrgTag());
                fileInfo.put("isPublic", file.isPublic());
                fileInfo.put("mergedAt", file.getMergedAt());
                fileList.add(fileInfo);
            }

            Map<String, Object> response = new HashMap<>();
            response.put("code", 200);
            response.put("message", "获取成功");
            response.put("data", fileList);
            
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            Map<String, Object> errorResponse = new HashMap<>();
            errorResponse.put("code", HttpStatus.INTERNAL_SERVER_ERROR.value());
            errorResponse.put("message", "获取文件列表失败: " + e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(errorResponse);
        }
    }

    /**
     * Batch re-vectorize all files
     * Admin can reindex all files, normal user can only reindex their own files
     * Clear old ES data and re-index all documents
     */
    @PostMapping("/reindex-all")
    public ResponseEntity<Map<String, Object>> reindexAllFiles(@RequestAttribute("userId") String userId) {
        LogUtils.PerformanceMonitor monitor = LogUtils.startPerformanceMonitor("REINDEX_ALL");
        try {
            LogUtils.logBusiness("REINDEX_ALL", userId, "开始批量重新索引所有文件");

            User user = userRepository.findById(Long.parseLong(userId))
                    .orElse(null);
            boolean isAdmin = user != null && User.Role.ADMIN.equals(user.getRole());
            
            List<FileUpload> completedFiles;
            if (isAdmin) {
                LogUtils.logBusiness("REINDEX_ALL", userId, "管理员模式：重新索引所有用户的文件");
                completedFiles = fileUploadRepository.findByStatus(1);
            } else {
                LogUtils.logBusiness("REINDEX_ALL", userId, "普通用户模式：仅重新索引自己的文件");
                completedFiles = fileUploadRepository.findByUserIdAndStatus(userId, 1);
            }
            
            if (completedFiles.isEmpty()) {
                Map<String, Object> response = new HashMap<>();
                response.put("code", 200);
                response.put("message", "没有需要处理的文件");
                response.put("processedCount", 0);
                return ResponseEntity.ok(response);
            }

            final int[] successCount = {0};
            final int[] failCount = {0};
            List<String> processedFiles = new ArrayList<>();
            List<String> failedFiles = new ArrayList<>();

            for (FileUpload fileUpload : completedFiles) {
                String fileMd5 = fileUpload.getFileMd5();
                String fileName = fileUpload.getFileName();
                
                try {
                    LogUtils.logBusiness("REINDEX_ALL", userId, "处理文件: %s (%s)", fileName, fileMd5);

                    String mergedPath = "merged/" + fileName;
                    String encodedPath = "merged/" + java.net.URLEncoder.encode(fileName, "UTF-8");
                    
                    InputStream fileStream = null;
                    try {
                        fileStream = minioClient.getObject(
                                GetObjectArgs.builder()
                                    .bucket("uploads")
                                    .object(mergedPath)
                                    .build()
                        );
                        LogUtils.logBusiness("REINDEX_ALL", userId, "找到文件(原始路径): %s", mergedPath);
                    } catch (Exception e1) {
                        LogUtils.logBusiness("REINDEX_ALL", userId, "原始路径未找到: %s, 尝试编码路径: %s", mergedPath, encodedPath);
                        try {
                            fileStream = minioClient.getObject(
                                    GetObjectArgs.builder()
                                        .bucket("uploads")
                                        .object(encodedPath)
                                        .build()
                            );
                            LogUtils.logBusiness("REINDEX_ALL", userId, "找到文件(编码路径): %s", encodedPath);
                        } catch (Exception e2) {
                            LogUtils.logBusinessError("REINDEX_ALL", userId, "MinIO中未找到文件: %s (尝试路径: %s, %s)", e2, fileName, mergedPath, encodedPath);
                            throw new RuntimeException("MinIO中未找到文件: " + fileName);
                        }
                    }
                    
                    try (InputStream finalFileStream = fileStream) {
                        InputStream bufferedStream = finalFileStream;
                        if (!finalFileStream.markSupported()) {
                            bufferedStream = new BufferedInputStream(finalFileStream);
                        }

                        parseService.parseAndSave(fileMd5, bufferedStream, 
                                fileUpload.getUserId(), fileUpload.getOrgTag(), fileUpload.isPublic());
                        
                        vectorizationService.vectorize(fileMd5, fileName,
                                fileUpload.getUserId(), fileUpload.getOrgTag(), fileUpload.isPublic());
                        
                        successCount[0]++;
                        processedFiles.add(fileName);
                        LogUtils.logBusiness("REINDEX_ALL", userId, "文件处理成功: %s", fileName);
                    }
                    
                } catch (Exception e) {
                    failCount[0]++;
                    failedFiles.add(fileName);
                    LogUtils.logBusinessError("REINDEX_ALL", userId, "文件处理失败: %s", e, fileName);
                }
            }

            Map<String, Object> response = new HashMap<>();
            response.put("code", 200);
            response.put("message", String.format("批量处理完成: 成功 %d 个, 失败 %d 个", successCount[0], failCount[0]));
            response.put("processedCount", successCount[0]);
            response.put("failedCount", failCount[0]);
            response.put("processedFiles", processedFiles);
            response.put("failedFiles", failedFiles);
            
            LogUtils.logBusiness("REINDEX_ALL", userId, "批量处理完成: 成功 %d, 失败 %d", successCount[0], failCount[0]);
            monitor.end("批量处理完成");
            return ResponseEntity.ok(response);
            
        } catch (Exception e) {
            LogUtils.logBusinessError("REINDEX_ALL", userId, "批量处理失败", e);
            monitor.end("批量处理失败: " + e.getMessage());
            
            Map<String, Object> errorResponse = new HashMap<>();
            errorResponse.put("code", HttpStatus.INTERNAL_SERVER_ERROR.value());
            errorResponse.put("message", "批量处理失败: " + e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(errorResponse);
        }
    }

    /**
     * 解析 isPublic 参数，支持多种格式
     * @param isPublicStr 传入的字符串参数
     * @return 解析后的布尔值
     */
    private boolean parseIsPublic(String isPublicStr) {
        if (isPublicStr == null) {
            return false;
        }
        String lower = isPublicStr.toLowerCase().trim();
        return "true".equals(lower) || "1".equals(lower) || "public".equals(lower) || "yes".equals(lower);
    }
}

