package com.yizhaoqi.smartpai.config;

import com.yizhaoqi.smartpai.utils.JwtUtils;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 授权过滤器
 * 用于从JWT令牌中提取用户ID并设置为请求属性
 * 权限检查由各控制器方法自行处理
 */
@Component
public class OrgTagAuthorizationFilter extends OncePerRequestFilter {

    private static final Logger logger = LoggerFactory.getLogger(OrgTagAuthorizationFilter.class);

    @Autowired
    private JwtUtils jwtUtils;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        try {
            String path = request.getRequestURI();
            
            String operation = "未知操作";
            if (path.contains("/chunk")) {
                operation = "分片上传";
            } else if (path.contains("/merge")) {
                operation = "合并分片";
            } else if (path.contains("/pending-tasks")) {
                operation = "获取未完成任务";
            } else if (path.contains("/process/")) {
                operation = "手动处理文件";
            } else if (path.contains("/unindexed-files")) {
                operation = "获取未索引文件";
            } else if (path.contains("/reindex-all")) {
                operation = "重新索引所有文件";
            } else if (path.contains("/uploads")) {
                operation = "获取用户文档";
            } else if (path.contains("/search/hybrid")) {
                operation = "混合检索";
            } else if ("DELETE".equals(request.getMethod()) && path.matches(".*/documents/[a-fA-F0-9]{32}.*")) {
                operation = "删除文档";
            }
            
            logger.info("处理{}请求: {}", operation, path);
            
            String token = extractToken(request);
            if (token != null) {
                String userId = jwtUtils.extractUserIdFromToken(token);
                String role = jwtUtils.extractRoleFromToken(token);
                if (userId != null) {
                    request.setAttribute("userId", userId);
                    request.setAttribute("role", role);
                    logger.debug("为{}请求设置userId属性: {}, role: {}", operation, userId, role);
                } else {
                    logger.warn("{}请求中无法从token提取userId", operation);
                }
            } else {
                logger.warn("{}请求中未找到有效token", operation);
            }
            
            filterChain.doFilter(request, response);
        } catch (Exception e) {
            logger.error("授权过滤器发生错误: {}", e.getMessage(), e);
            response.setStatus(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
        }
    }
    
    private String extractToken(HttpServletRequest request) {
        String bearerToken = request.getHeader("Authorization");
        if (bearerToken != null && bearerToken.startsWith("Bearer ")) {
            return bearerToken.substring(7);
        }
        return null;
    }
} 