-- 在 Flyway 记录 V13 之前校验新库凭据，修正配置后可以直接重试。
SET @bootstrap_admin_hash = '${bootstrapAdminPasswordHash}';
SELECT CASE WHEN EXISTS (
        SELECT 1 FROM information_schema.tables WHERE table_schema = CURRENT_SCHEMA AND table_name = 'user_account'
    ) OR REGEXP_LIKE(@bootstrap_admin_hash, '^[$]2[aby][$](0[4-9]|[12][0-9]|3[01])[$][./A-Za-z0-9]{53}$')
    THEN TRUE ELSE SIGNAL('45000', 'bootstrapAdminPasswordHash 必须提供有效的 BCrypt 哈希') END;
SET @bootstrap_admin_hash = NULL;
