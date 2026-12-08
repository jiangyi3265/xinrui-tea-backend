package com.ruoyi.web.tea;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/** Internal transaction-backed maintenance; no public HTTP endpoint. */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name="tea.settlement-maintenance-enabled", havingValue="true")
public class TeaSettlementScheduler {
    private static final Logger LOG=LoggerFactory.getLogger(TeaSettlementScheduler.class);
    private final TeaBusinessService business;
    public TeaSettlementScheduler(TeaBusinessService business) { this.business=business; }
    @Scheduled(initialDelay=15000, fixedDelay=30000)
    public void settleInventory() {
        Map<String,Object> actor=new LinkedHashMap<>();
        actor.put("userId",0L); actor.put("userName","system-settlement");
        try {
            Map<String,Object> result=business.execute("/tea/_settlement-maintenance",Collections.emptyMap(),"","PUT",actor);
            if(!Integer.valueOf(200).equals(result.get("code"))) LOG.warn("Settlement maintenance rejected");
        } catch(Exception failure) { LOG.warn("Settlement maintenance failed; transaction rolled back ({})",failure.getClass().getSimpleName()); }
    }
}
