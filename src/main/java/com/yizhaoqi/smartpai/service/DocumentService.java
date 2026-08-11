package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.model.FileUpload;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.DocumentVectorRepository;
import com.yizhaoqi.smartpai.repository.FileUploadRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import io.minio.GetObjectArgs;
import io.minio.GetPresignedObjectUrlArgs;
import io.minio.MinioClient;
import io.minio.RemoveObjectArgs;
import io.minio.http.Method;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.sax.BodyContentHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 文档管理服务类
 * 负责文档的删除等管理操作
 */
@Service
public class DocumentService {

    private static final Logger logger = LoggerFactory.getLogger(DocumentService.class);

    @Autowired
    private FileUploadRepository fileUploadRepository;

    @Autowired
    private DocumentVectorRepository documentVectorRepository;

    @Autowired
    private MinioClient minioClient;

    @Autowired
    private ElasticsearchService elasticsearchService;

    @Autowired
    private UserRepository userRepository;

    /**
     * 删除文档及其相关数据
     * 该方法将删除:
     * 1. FileUpload记录
     * 2. DocumentVector记录
     * 3. MinIO中的文件
     * 4. Elasticsearch中的向量数据
     *
     * @param fileMd5 文件MD5
     */
    @Transactional
    public void deleteDocument(String fileMd5, String userId) {
        /**
         * 日志打印
         */
        logger.info("开始删除文档: {}", fileMd5);

        /**
         * 这个是获取文件的数据库信息
         * 是整个文件
         */
        try {
            // 获取文件信息以获取文件名
            FileUpload fileUpload = fileUploadRepository.findByFileMd5AndUserId(fileMd5, userId)
                    .orElseThrow(() -> new RuntimeException("文件不存在"));

            /**
             * 第一步是进行ES的数据删除
             * 删除ES中的向量数据
             */
            // 1. 删除Elasticsearch中的数据
            try {
                /**
                 * 调用ES客户端进行删除
                 */
                elasticsearchService.deleteByFileMd5(fileMd5);
                logger.info("成功从Elasticsearch删除文档: {}", fileMd5);
            } catch (Exception e) {
                logger.error("从Elasticsearch删除文档时出错: {}", fileMd5, e);
                // 继续删除其他数据
            }

            /**
             * 第二部是删除Minio中的数据
             * 这个是通过数据库中的Miniio路径进行Minio文件路径构造
             * 取Minio进行进行文件删除
             * 同样是调用API
             */
            // 2. 删除MinIO中的文件
            try {
                String objectName = "merged/" + fileUpload.getFileName();
                /**
                 * 直接调用的是Minio的客户端
                 */
                minioClient.removeObject(
                        RemoveObjectArgs.builder()
                                .bucket("uploads")
                                .object(objectName)
                                .build()
                );
                logger.info("成功从MinIO删除文件: {}", objectName);
            } catch (Exception e) {
                logger.error("从MinIO删除文件时出错: {}", fileMd5, e);
                // 继续删除其他数据
            }

            /**
             * 写一部就是删除数据库中文件的分片信息了
             * 同时也是直接调用API
             */
            // 3. 删除DocumentVector记录
            try {
                documentVectorRepository.deleteByFileMd5(fileMd5);
                logger.info("成功删除文档向量记录: {}", fileMd5);
            } catch (Exception e) {
                logger.error("删除文档向量记录时出错: {}", fileMd5, e);
                // 继续删除其他数据
            }

            /**
             * 最后删除数据中这个额文件信息
             * 这个是总的信息
             */
            // 4. 删除FileUpload记录
            fileUploadRepository.deleteByFileMd5(fileMd5);
            logger.info("成功删除文件上传记录: {}", fileMd5);
            
            logger.info("文档删除完成: {}", fileMd5);
        } catch (Exception e) {
            logger.error("删除文档过程中发生错误: {}", fileMd5, e);
            throw new RuntimeException("删除文档失败: " + e.getMessage(), e);
        }
    }
    
    /**
     * 获取用户可访问的所有文件列表
     * 包括用户自己的文件和公开文件
     *
     * @param userId 用户ID
     * @return 用户可访问的文件列表
     */
    public List<FileUpload> getAccessibleFiles(String userId, String orgTags) {
        logger.info("获取用户可访问文件列表: userId={}", userId);

        try {
            // 只返回用户自己的文件和公开文件
            List<FileUpload> files = fileUploadRepository.findByUserIdOrIsPublicTrue(userId);
            logger.debug("用户可访问文件: 个人文件+公开文件, userId={}, fileCount={}", userId, files.size());

            // 打印所有找到的文件的详细信息
            for (FileUpload f : files) {
                logger.debug("可访问文件: fileName={}, userId={}, isPublic={}", f.getFileName(), f.getUserId(), f.isPublic());
            }

            logger.info("成功获取用户可访问文件列表: userId={}, fileCount={}", userId, files.size());
            return files;
        } catch (Exception e) {
            logger.error("获取用户可访问文件列表失败: userId={}", userId, e);
            throw new RuntimeException("获取可访问文件列表失败: " + e.getMessage(), e);
        }
    }
    
    /**
     * 获取用户上传的所有文件列表
     *
     * @param userId 用户ID
     * @return 用户上传的文件列表
     */
    public List<FileUpload> getUserUploadedFiles(String userId) {
        logger.info("获取用户上传的文件列表: userId={}", userId);
        
        try {
            List<FileUpload> files = fileUploadRepository.findByUserId(userId);
            logger.info("成功获取用户上传的文件列表: userId={}, fileCount={}", userId, files.size());
            return files;
        } catch (Exception e) {
            logger.error("获取用户上传的文件列表失败: userId={}", userId, e);
            throw new RuntimeException("获取用户上传的文件列表失败: " + e.getMessage(), e);
        }
    }
    
    /**
     * 生成文件下载链接（带权限检查）
     * 
     * @param fileMd5 文件MD5
     * @param userId  当前用户ID
     * @return 预签名下载URL，如果无权限则返回null
     */
    public String generateDownloadUrl(String fileMd5, String userId) {
        /**
         * 这个是生成minio中的下载地址，需要先检查权限
         */
        logger.info("生成文件下载链接: fileMd5={}, userId={}", fileMd5, userId);
        
        try {
            // 从数据库获取文件信息
            /**
             * 先通过数据库获取文件名字和权限信息
             */
            FileUpload fileUpload = fileUploadRepository.findByFileMd5(fileMd5)
                    .orElseThrow(() -> new RuntimeException("文件不存在: " + fileMd5));

            /**
             * 权限检查：只有文件所有者或公开文件才能生成下载链接
             */
            if (!hasAccessToFile(fileUpload, userId)) {
                logger.warn("用户无权限访问文件: fileMd5={}, userId={}, fileOwner={}, isPublic={}", 
                        fileMd5, userId, fileUpload.getUserId(), fileUpload.isPublic());
                return null;
            }

            /**
             * 拼接到miniio中的名字
             * 取minio中查找
             */
            // MinIO中的对象路径格式: merged/文件名
            String objectName = "merged/" + fileUpload.getFileName();

            /**
             * 生成一个URL供前端下载
             */
            // 生成预签名URL，有效期1小时
            String presignedUrl = minioClient.getPresignedObjectUrl(
                    GetPresignedObjectUrlArgs.builder()
                            .method(Method.GET)
                            .bucket("uploads")
                            .object(objectName)
                            .expiry(3600) // 1小时有效期
                            .build()
            );
            
            logger.info("成功生成文件下载链接: fileMd5={}, fileName={}, objectName={}", 
                    fileMd5, fileUpload.getFileName(), objectName);
            /**
             * 返回URL
             *
             */
            return presignedUrl;
        } catch (Exception e) {
            logger.error("生成文件下载链接失败: fileMd5={}", fileMd5, e);
            return null;
        }
    }
    
    /**
     * 检查用户是否有权限访问文件
     * 
     * @param fileUpload 文件信息
     * @param userId     用户ID
     * @return 如果有权限返回true，否则返回false
     */
    public boolean hasAccessToFile(FileUpload fileUpload, String userId) {
        // 公开文件所有人都可以访问
        if (fileUpload.isPublic()) {
            return true;
        }
        // 文件所有者可以访问
        if (userId != null && userId.equals(fileUpload.getUserId())) {
            return true;
        }
        // 管理员可以访问所有文件（这里可以扩展管理员权限检查）
        return false;
    }
    
    /**
     * 保留原方法供向后兼容使用（不推荐，会记录警告）
     */
    public String generateDownloadUrl(String fileMd5) {
        logger.warn("使用了不带权限检查的 generateDownloadUrl 方法，请使用带 userId 参数的版本");
        return generateDownloadUrl(fileMd5, null);
    }
    
    /**
     * 获取文件预览内容
     * 
     * @param fileMd5 文件MD5
     * @param fileName 文件名
     * @return 文件预览内容，对于文本文件返回前几KB内容，非文本文件返回文件信息
     */
    public String getFilePreviewContent(String fileMd5, String fileName) {
        logger.info("获取文件预览内容: fileMd5={}, fileName={}", fileMd5, fileName);

        try {
            String objectName = "merged/" + fileName;
            String fileExtension = getFileExtension(fileName).toLowerCase();
            
            try (InputStream inputStream = minioClient.getObject(
                    GetObjectArgs.builder()
                            .bucket("uploads")
                            .object(objectName)
                            .build())) {

                if (isTextFile(fileExtension)) {
                    BufferedReader reader = new BufferedReader(new InputStreamReader(inputStream, "UTF-8"));
                    StringBuilder content = new StringBuilder();
                    String line;
                    int bytesRead = 0;
                    int maxBytes = 10240;
                    
                    while ((line = reader.readLine()) != null && bytesRead < maxBytes) {
                        content.append(line).append("\n");
                        bytesRead += line.getBytes("UTF-8").length + 1;
                    }
                    
                    String result = content.toString();
                    if (bytesRead >= maxBytes) {
                        result += "\n... (内容已截断，仅显示前10KB)";
                    }
                    logger.info("成功获取文本文件预览内容: fileMd5={}, contentLength={}", fileMd5, result.length());
                    return result;
                } else if (isDocumentFile(fileExtension)) {
                    BufferedInputStream bufferedStream = new BufferedInputStream(inputStream);
                    BodyContentHandler handler = new BodyContentHandler(102400);
                    Metadata metadata = new Metadata();
                    ParseContext context = new ParseContext();
                    AutoDetectParser parser = new AutoDetectParser();
                    
                    parser.parse(bufferedStream, handler, metadata, context);
                    
                    String content = handler.toString();
                    if (content.length() > 10000) {
                        content = content.substring(0, 10000) + "\n\n... (内容已截断)";
                    }
                    
                    logger.info("成功解析文档预览内容: fileMd5={}, contentLength={}", fileMd5, content.length());
                    return content;
                } else {
                    FileUpload fileUpload = fileUploadRepository.findByFileMd5(fileMd5)
                            .orElseThrow(() -> new RuntimeException("文件不存在: " + fileMd5));
                    
                    String fileInfo = String.format(
                        "文件名: %s\n" +
                        "文件大小: %s\n" +
                        "文件类型: %s\n" +
                        "上传时间: %s\n\n" +
                        "此文件类型不支持预览，请下载后查看。",
                        fileName,
                        formatFileSize(fileUpload.getTotalSize()),
                        fileExtension.toUpperCase(),
                        fileUpload.getCreatedAt()
                    );
                    
                    logger.info("返回非文本文件信息: fileMd5={}", fileMd5);
                    return fileInfo;
                }
            }
            
        } catch (Exception e) {
            logger.error("获取文件预览内容失败: fileMd5={}, fileName={}", fileMd5, fileName, e);
            return "预览失败: " + e.getMessage();
        }
    }
    
    /**
     * 获取文件扩展名
     */
    private String getFileExtension(String fileName) {
        int lastDotIndex = fileName.lastIndexOf('.');
        if (lastDotIndex == -1) {
            return "";
        }
        return fileName.substring(lastDotIndex + 1);
    }
    
    /**
     * 判断是否为文本文件（可直接读取）
     */
    private boolean isTextFile(String extension) {
        String[] textExtensions = {
            "txt", "md", "html", "htm", "xml", "json", 
            "csv", "log", "java", "js", "ts", "py", "cpp", "c", "h", "css", 
            "scss", "less", "sql", "yml", "yaml", "properties", "conf", "config"
        };
        
        return Arrays.stream(textExtensions)
                .anyMatch(ext -> ext.equalsIgnoreCase(extension));
    }
    
    /**
     * 判断是否为文档文件（需要Tika解析）
     */
    private boolean isDocumentFile(String extension) {
        String[] documentExtensions = {
            "doc", "docx", "pdf", "ppt", "pptx", "xls", "xlsx", 
            "rtf", "odt", "ods", "odp"
        };
        
        return Arrays.stream(documentExtensions)
                .anyMatch(ext -> ext.equalsIgnoreCase(extension));
    }
    
    /**
     * 格式化文件大小
     */
    private String formatFileSize(Long size) {
        if (size == null) return "未知";
        
        if (size < 1024) {
            return size + " B";
        } else if (size < 1024 * 1024) {
            return String.format("%.1f KB", size / 1024.0);
        } else if (size < 1024 * 1024 * 1024) {
            return String.format("%.1f MB", size / (1024.0 * 1024.0));
        } else {
            return String.format("%.1f GB", size / (1024.0 * 1024.0 * 1024.0));
        }
    }
} 