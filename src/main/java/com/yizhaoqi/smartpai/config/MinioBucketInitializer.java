package com.yizhaoqi.smartpai.config;

import io.minio.MinioClient;
import io.minio.MakeBucketArgs;
import io.minio.BucketExistsArgs;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

@Component
@Order(0)
public class MinioBucketInitializer implements CommandLineRunner {
    private static final Logger logger = LoggerFactory.getLogger(MinioBucketInitializer.class);

    @Autowired
    private MinioClient minioClient;

    @Value("${minio.bucketName:uploads}")
    private String bucketName;

    @Override
    public void run(String... args) throws Exception {
        try {
            boolean bucketExists = minioClient.bucketExists(BucketExistsArgs.builder()
                    .bucket(bucketName)
                    .build());

            if (bucketExists) {
                logger.info("MinIO bucket '{}' 已存在", bucketName);
            } else {
                logger.info("创建 MinIO bucket: {}", bucketName);
                minioClient.makeBucket(MakeBucketArgs.builder()
                        .bucket(bucketName)
                        .build());
                logger.info("MinIO bucket '{}' 创建成功", bucketName);
            }
        } catch (Exception e) {
            logger.error("初始化 MinIO bucket 失败: {}", e.getMessage(), e);
        }
    }
}
