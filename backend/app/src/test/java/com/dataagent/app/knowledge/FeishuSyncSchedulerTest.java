package com.dataagent.app.knowledge;

import com.dataagent.app.config.KnowledgeSchedulingConfiguration;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;

import static org.junit.jupiter.api.Assertions.*;

class FeishuSyncSchedulerTest {
    @Test void firesAtShanghaiThree() throws Exception {
        Scheduled schedule = FeishuSyncScheduler.class.getMethod("syncDaily").getAnnotation(Scheduled.class);
        assertEquals("Asia/Shanghai", schedule.zone());
        CronExpression cron = CronExpression.parse(schedule.cron());
        ZonedDateTime midnight = ZonedDateTime.of(2026, 12, 13, 0, 0, 0, 0, ZoneId.of(schedule.zone()));
        assertEquals(midnight.plusHours(3), cron.next(midnight));
        assertEquals(midnight.plusDays(1).plusHours(3), cron.next(midnight.plusHours(3)));
    }

    @Test void skipsDatabaseWithoutCredentials() {
        FeishuSyncScheduler scheduler = new FeishuSyncScheduler(null, null, null, new FeishuDocumentClient("", ""));
        assertDoesNotThrow(scheduler::syncDaily);
    }

    @Test void disablingRagRemovesSchedule() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources()
                    .addFirst(new MapPropertySource("test", Map.of("app.rag.enabled", false)));
            context.register(KnowledgeSchedulingConfiguration.class);
            context.refresh();
            assertTrue(context.getBeansOfType(FeishuSyncScheduler.class).isEmpty());
        }
    }
}
