package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.exception.CustomException;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.UserRepository;
import com.yizhaoqi.smartpai.utils.PasswordUtil;
import io.minio.MinioClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.domain.PageImpl;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.HashSet;

/**
 * UserService 类用于处理用户注册和认证相关的业务逻辑。
 */
@Service
public class UserService {

    private static final Logger logger = LoggerFactory.getLogger(UserService.class);

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private MinioClient minioClient;

    @Autowired
    private String minioPublicUrl;

    /**
     * 注册新用户。
     *
     * @param username 要注册的用户名
     * @param password 要注册的用户密码
     * @throws CustomException 如果用户名已存在，则抛出异常
     */
    @Transactional
    public void registerUser(String username, String password) {
        /**
         * 检查数据库中是否已存在该用户名，保证用户名的唯一性
          */
        if (userRepository.findByUsername(username).isPresent()) {
            /**
             * 若用户名已存在，抛出自定义异常，状态码为 400 Bad Request
             *  同样进行异常返回
              */
            throw new CustomException("Username already exists", HttpStatus.BAD_REQUEST);
        }

        /**
         * 下面开始用户的注册工作
         * 设置用户名，设置密码
         * 设置用户属性为普通用户
         * 同时对密码进行加密
         */
        User user = new User();
        user.setUsername(username);
        // 对密码进行加密处理并设置到 User 对象中
        user.setPassword(PasswordUtil.encode(password));
        // 设置用户角色为普通用户
        user.setRole(User.Role.USER);
        // 设置用户状态为启用
        user.setStatus(true);
        
        // 保存用户
        userRepository.save(user);
        
        logger.info("User registered successfully: {}", username);
    }
    
    /**
     * 生成随机密码
     */
    private String generateRandomPassword() {
        // 生成16位随机密码
        String chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789!@#$%^&*()";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 16; i++) {
            int index = (int) (Math.random() * chars.length());
            sb.append(chars.charAt(index));
        }
        return sb.toString();
    }

    /**
     * 创建管理员用户。
     *
     * @param username 要注册的管理员用户名
     * @param password 要注册的管理员密码
     * @param creatorUsername 创建者的用户名（必须是已存在的管理员）
     * @throws CustomException 如果用户名已存在或创建者不是管理员，则抛出异常
     */
    public void createAdminUser(String username, String password, String creatorUsername) {
        // 验证创建者是否为管理员
        User creator = userRepository.findByUsername(creatorUsername)
                .orElseThrow(() -> new CustomException("Creator not found", HttpStatus.NOT_FOUND));
        
        if (creator.getRole() != User.Role.ADMIN) {
            throw new CustomException("Only administrators can create admin accounts", HttpStatus.FORBIDDEN);
        }
        
        // 检查数据库中是否已存在该用户名
        if (userRepository.findByUsername(username).isPresent()) {
            throw new CustomException("Username already exists", HttpStatus.BAD_REQUEST);
        }
        
        User adminUser = new User();
        adminUser.setUsername(username);
        adminUser.setPassword(PasswordUtil.encode(password));
        adminUser.setRole(User.Role.ADMIN);
        adminUser.setStatus(true);
        userRepository.save(adminUser);
    }

    /**
     * 对用户进行认证。
     *
     * @param username 要认证的用户名
     * @param password 要认证的用户密码
     * @return 认证成功后返回用户的用户名
     * @throws CustomException 如果用户名或密码无效，则抛出异常
     */
    public String authenticateUser(String username, String password) {
        /**
         * 这个是数据库查表
         * 通过一个Optional进行对象判断
         * 如果放回的Optional<>有内容，就不会执行orElseThrow
         * 如果没有内容就会执行orElseThrow里的方法
         */
        User user = userRepository.findByUsername(username)
                .orElseThrow(() -> new CustomException("Invalid username or password", HttpStatus.UNAUTHORIZED));
        // 比较输入的密码和数据库中存储的加密密码是否匹配
        /**
         * 这个密码比较是通过BCrypt 加密算法。BCrypt 有一个非常重要的特性：不可逆性和随机盐值（Salting）。
         * 原理：
         * matches 方法内部发生了什么？
         * 既然密文是随机生成的，那怎么比对呢？这就是 encoder.matches() 的神奇之处：
         *
         * 它先从数据库获取的密文（encodedPassword）中提取出当初加密时使用的“盐值”。
         *
         * 它使用这个“盐值”对你刚才输入的明文（rawPassword）进行一次同样的哈希运算。
         *
         * 比对生成的哈希值是否与数据库中的密文一致。
         */
        if (!PasswordUtil.matches(password, user.getPassword())) {
            // 若不匹配，抛出自定义异常，状态码为 401 Unauthorized
            throw new CustomException("Invalid username or password", HttpStatus.UNAUTHORIZED);
        }
        // 检查用户是否被禁用（status为null的现有用户视为启用状态）
        if (user.getStatus() != null && !user.getStatus()) {
            throw new CustomException("User account is disabled", HttpStatus.FORBIDDEN);
        }
        // 认证成功，返回用户的用户名
        return user.getUsername();
    }

    /**
     * 获取用户列表，支持分页和过滤
     * 
     * @param keyword 搜索关键词
     * @param status 用户状态过滤
     * @param page 页码
     * @param size 每页大小
     * @return 用户列表数据
     */
    public Map<String, Object> getUserList(String keyword, Integer status, int page, int size) {
        // 页码从1开始，需要转换为从0开始
        int pageIndex = page > 0 ? page - 1 : 0;
        // 创建分页请求
        Pageable pageable = PageRequest.of(pageIndex, size, Sort.by("createdAt").descending());
        
        // 使用 JPA 分页查询
        Page<User> userPage = userRepository.findAll(pageable);
        
        // 手动过滤
        List<User> filteredUsers = userPage.getContent().stream()
                .filter(user -> {
                    // 过滤关键词
                    if (keyword != null && !keyword.isEmpty()) {
                        boolean matchesKeyword = user.getUsername().contains(keyword);
                        if (!matchesKeyword) {
                            return false;
                        }
                    }
                    
                    // 过滤状态
                    if (status != null) {
                        Boolean userStatus = user.getStatus();
                        return userStatus != null && userStatus == (status == 1);
                    }
                    
                    return true;
                })
                .collect(Collectors.toList());
                    
        userPage = new PageImpl<>(filteredUsers, pageable, filteredUsers.size());
        
        // 转换为前端需要的格式
        List<Map<String, Object>> userList = userPage.getContent().stream()
                .map(user -> {
                    Map<String, Object> userMap = new HashMap<>();
                    userMap.put("userId", user.getId());
                    userMap.put("username", user.getUsername());
                    userMap.put("status", user.getStatus() == null || user.getStatus() ? 1 : 0);
                    userMap.put("email", "");
                    userMap.put("createTime", user.getCreatedAt());
                    userMap.put("lastLoginTime", user.getUpdatedAt());
                    
                    return userMap;
                })
                .collect(Collectors.toList());
        
        // 构建返回结果
        Map<String, Object> result = new HashMap<>();
        result.put("content", userList);
        result.put("totalElements", userPage.getTotalElements());
        result.put("totalPages", userPage.getTotalPages());
        result.put("size", userPage.getSize());
        result.put("number", userPage.getNumber() + 1); // 转换为从1开始的页码
        
        return result;
    }
    
    /**
     * 启用/禁用用户
     * 
     * @param userId 用户ID
     * @param status 状态：true表示启用，false表示禁用
     * @param adminUsername 管理员用户名
     */
    @Transactional
    public void toggleUserStatus(Long userId, Boolean status, String adminUsername) {
        // 验证操作者是否为管理员
        User admin = userRepository.findByUsername(adminUsername)
                .orElseThrow(() -> new CustomException("Admin not found", HttpStatus.NOT_FOUND));
        
        if (admin.getRole() != User.Role.ADMIN) {
            throw new CustomException("Only administrators can toggle user status", HttpStatus.FORBIDDEN);
        }
        
        // 查找用户
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new CustomException("User not found", HttpStatus.NOT_FOUND));
        
        // 不能禁用自己
        if (user.getId().equals(admin.getId())) {
            throw new CustomException("Cannot disable yourself", HttpStatus.BAD_REQUEST);
        }
        
        // 不能禁用其他管理员
        if (user.getRole() == User.Role.ADMIN && !status) {
            throw new CustomException("Cannot disable other administrators", HttpStatus.FORBIDDEN);
        }
        
        // 更新用户状态
        user.setStatus(status);
        userRepository.save(user);
        
        logger.info("User status toggled: {} -> {}", user.getUsername(), status);
    }
}

