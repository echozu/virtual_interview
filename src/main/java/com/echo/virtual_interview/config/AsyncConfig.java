package com.echo.virtual_interview.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * 异步线程池配置
 * 为元数据处理创建独立线程池，避免与其他异步任务冲突
 */
@Configuration
@EnableAsync
public class AsyncConfig {

    /**
     * 元数据处理专用线程池
     */
    @Bean(name = "metadataExecutor")
    public Executor metadataExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        // 核心线程数：根据服务器CPU核心数调整，一般为 CPU核心数 + 1
        executor.setCorePoolSize(5);
        // 最大线程数：处理峰值负载
        executor.setMaxPoolSize(10);
        // 队列容量：缓冲任务，避免线程数骤增
        executor.setQueueCapacity(100);
        // 线程名称前缀：便于日志追踪
        executor.setThreadNamePrefix("metadata-async-");
        // 线程空闲时间：超过此时间的空闲线程会被回收
        executor.setKeepAliveSeconds(60);
        // 拒绝策略：当任务过多时如何处理
        // 采用"调用者运行"策略，让提交任务的线程执行任务，避免任务丢失
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        // 初始化线程池
        executor.initialize();
        return executor;
    }
}
