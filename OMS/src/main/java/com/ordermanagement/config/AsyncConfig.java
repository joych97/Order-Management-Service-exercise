package com.ordermanagement.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.AsyncConfigurer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;

@Configuration
public class AsyncConfig implements AsyncConfigurer {

    @Value("${order.finalization.async.core-pool-size:4}")
    private int corePoolSize;

    @Value("${order.finalization.async.max-pool-size:8}")
    private int maxPoolSize;

    @Value("${order.finalization.async.queue-capacity:100}")
    private int queueCapacity;

    @Value("${order.finalization.async.thread-name-prefix:order-finalizer-}")
    private String threadNamePrefix;

    /**
     * Dedicated executor for order finalization tasks.
     * Sized to handle bursts without overwhelming the DB connection pool.
     */
    @Bean(name = "orderFinalizationExecutor")
    public Executor orderFinalizationExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(corePoolSize);
        executor.setMaxPoolSize(maxPoolSize);
        executor.setQueueCapacity(queueCapacity);
        executor.setThreadNamePrefix(threadNamePrefix);
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        return executor;
    }

    @Override
    public Executor getAsyncExecutor() {
        return orderFinalizationExecutor();
    }
}
