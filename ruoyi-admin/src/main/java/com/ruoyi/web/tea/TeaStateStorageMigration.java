package com.ruoyi.web.tea;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Explicit, reversible storage migration; never runs on application startup. */
public final class TeaStateStorageMigration {
    static final String SCHEMA = "CREATE TABLE IF NOT EXISTS tea_business_blob (sha256 CHAR(64) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,data_url LONGTEXT CHARACTER SET ascii NOT NULL,created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP) ENGINE=InnoDB";

    static Map<String,Object> migrate(JdbcTemplate jdbc, ObjectMapper json, boolean compact) throws Exception {
        long revision = jdbc.queryForObject("SELECT revision FROM tea_business_state WHERE id=1 FOR UPDATE",Long.class);
        String before = jdbc.queryForObject("SELECT state_json FROM tea_business_state WHERE id=1 FOR UPDATE",String.class);
        String expanded = TeaStateBlobs.inflate(jdbc,json,TeaStateDocuments.inflate(jdbc,json,before,true),true);
        String after = compact ? json.writeValueAsString(TeaStateDocuments.root(jdbc,json,TeaStateBlobs.pack(jdbc,json.readValue(expanded,Object.class)))) : expanded;
        if (!json.readTree(expanded).equals(json.readTree(TeaStateBlobs.inflate(jdbc,json,TeaStateDocuments.inflate(jdbc,json,after,true),true))))
            throw new IllegalStateException("Storage migration changed business data");
        boolean changed = !json.readTree(before).equals(json.readTree(after));
        if (changed) {
            int updated = jdbc.update("UPDATE tea_business_state SET state_json=?,engine_snapshot=NULL,revision=revision+1,updated_at=CURRENT_TIMESTAMP WHERE id=1 AND revision=?",after,revision);
            if (updated!=1) throw new IllegalStateException("Storage migration revision changed");
            jdbc.update("INSERT INTO tea_business_audit(revision,actor,route,method) VALUES(?,?,?,?)",revision+1,"storage-migration","/internal/image-storage/"+(compact?"compact":"expand"),"MIGRATE");
        }
        return Map.of("changed",changed,"businessDataVerified",true,"bytesBefore",before.getBytes(StandardCharsets.UTF_8).length,"bytesAfter",after.getBytes(StandardCharsets.UTF_8).length,"imageCount",jdbc.queryForObject("SELECT COUNT(*) FROM tea_business_blob",Long.class));
    }

    public static void main(String[] args) {
        try {
            if (args.length!=1 || !(args[0].equals("compact") || args[0].equals("expand"))) throw new IllegalArgumentException("compact or expand required");
            DriverManagerDataSource ds = new DriverManagerDataSource(System.getenv("DB_URL"),System.getenv("DB_USERNAME"),System.getenv("DB_PASSWORD"));
            JdbcTemplate jdbc = new JdbcTemplate(ds);
            jdbc.execute(SCHEMA);
            jdbc.execute(TeaStateDocuments.SCHEMA);
            if(jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='tea_business_state' AND column_name='engine_snapshot'",Integer.class)==0)
                jdbc.execute("ALTER TABLE tea_business_state ADD COLUMN engine_snapshot VARCHAR(100) NULL");
            ObjectMapper json = new ObjectMapper();
            Map<String,Object> result = new TransactionTemplate(new DataSourceTransactionManager(ds)).execute(status -> {
                try { return migrate(jdbc,json,args[0].equals("compact")); }
                catch (Exception e) { throw new IllegalStateException("Storage migration verification failed",e); }
            });
            System.out.println(json.writeValueAsString(result));
        } catch (Exception e) {
            // SQL exceptions may include image/payment contents; keep them private.
            System.err.println("Storage migration failed; transaction rolled back: "+e.getClass().getSimpleName());
            System.exit(1);
        }
    }
}
