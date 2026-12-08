package com.xiaozhi;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.AutoConfigurationExcludeFilter;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Dialogue 独立启动入口
 * <p>
 * 包含：WebSocket/MQTT。
 * 可横向扩展，通过 Redis Pub/Sub 与其他实例协作。
 * <p>
 */
@SpringBootApplication
@EnableCaching
@EnableScheduling
@EnableAsync
@ComponentScan(
    basePackages = {
        // xiaozhi-common
        "com.xiaozhi.common",
        "com.xiaozhi.communication",
        "com.xiaozhi.utils",
        // xiaozhi-service (dialogue 需要的部分)
        "com.xiaozhi.config",
        "com.xiaozhi.storage",
        "com.xiaozhi.device",
        "com.xiaozhi.mcptoolexclude",
        "com.xiaozhi.message",
        "com.xiaozhi.operationlog",   // LibraryConfirmActionFunction 注入 OperationLogService
        "com.xiaozhi.monitoring",
        "com.xiaozhi.role",
        "com.xiaozhi.summary",
        "com.xiaozhi.task",
        "com.xiaozhi.verifycode",
        // 2026-12-08 补：KnowledgeKbFilterProvider 从 com.xiaozhi.knowledge（server）移到
        // com.xiaozhi.knowledge.service（service），本进程才扫得到它。
        // 不扫的后果：KbFilterProvider 取不到实例 → resolveKbIds 返回 null →
        // buildFilter 退化成旧口径 user_id=我 OR scope='shared'，与 Web 链路不一致
        // （停用库仍可检索、payload 的 scope/user_id 变成事实权限来源）。
        //
        // 依赖链：KnowledgeKbFilterProvider → KnowledgeBaseServiceImpl → KnowledgeConvert
        // （MapStruct 的 @Mapper(componentModel="spring")，必须被扫描才能生成注入点）。
        // 所以 service 与 convert 两个子包都要扫；不扫整个 com.xiaozhi.knowledge，
        // 因为那底下还有 KnowledgeController、KnowledgeUploadSizeFilter 等纯 HTTP 组件。
        "com.xiaozhi.knowledge.service",
        "com.xiaozhi.knowledge.convert",
        // xiaozhi-ai
        "com.xiaozhi.ai",
        // xiaozhi-dialogue
        "com.xiaozhi.dialogue",
    },
    excludeFilters = {
        @ComponentScan.Filter(type = FilterType.CUSTOM, classes = AutoConfigurationExcludeFilter.class)
    }
)
@MapperScan({
    "com.xiaozhi.config.dal.mysql.mapper",
    "com.xiaozhi.device.dal.mysql.mapper",
    "com.xiaozhi.mcptoolexclude.dal.mysql.mapper",
    "com.xiaozhi.message.dal.mysql.mapper",
    "com.xiaozhi.operationlog.dal.mysql.mapper",
    "com.xiaozhi.role.dal.mysql.mapper",
    "com.xiaozhi.summary.dal.mysql.mapper",
    "com.xiaozhi.verifycode.dal.mysql.mapper",
    // 2026-12-08 补：KnowledgeKbFilterProvider 依赖 KnowledgeBaseService → KnowledgeBaseMapper
    "com.xiaozhi.knowledge.dal.mysql.mapper",
})
public class DialogueApplication {

    public static void main(String[] args) {
        SpringApplication.run(DialogueApplication.class, args);
    }
}
