-- 本地登录账号以固定 ID 关联平台绑定，登录名可由数据库配置。
CREATE TABLE IF NOT EXISTS agent_account (
    account_id text PRIMARY KEY CHECK (account_id = 'owner'),
    username text NOT NULL CHECK (username <> '' AND username = btrim(username)),
    password_hash text NOT NULL CHECK (password_hash ~ '^\$2[aby]\$[0-9]{2}\$[./A-Za-z0-9]{53}$')
);
COMMENT ON COLUMN agent_account.account_id IS '本地账号的稳定 ID，当前单用户部署使用 owner';
COMMENT ON COLUMN agent_account.username IS '用户在 Data Agent 登录表单中输入的账号';
COMMENT ON COLUMN agent_account.password_hash IS '用于登录验证的 BCrypt 密码哈希';

-- 会话标识及关联数据。
CREATE TABLE IF NOT EXISTS agent_session (
    id varchar(36) PRIMARY KEY,
    agent_key text NOT NULL,
    active_run_id varchar(36)
);
COMMENT ON COLUMN agent_session.id IS '会话标识';
COMMENT ON COLUMN agent_session.agent_key IS '会话绑定的 Agent';
COMMENT ON COLUMN agent_session.active_run_id IS '当前占用会话的运行';

-- 新会话记录认证归属，未绑定账号的历史会话不进入新的运行时。
ALTER TABLE agent_session ADD COLUMN IF NOT EXISTS account_id text;
ALTER TABLE agent_session ADD COLUMN IF NOT EXISTS login_name text;
ALTER TABLE agent_session ADD COLUMN IF NOT EXISTS graph_checkpoint_id text;
COMMENT ON COLUMN agent_session.account_id IS '创建会话的稳定账号主键';
COMMENT ON COLUMN agent_session.login_name IS '创建时认证主体的登录名';
COMMENT ON COLUMN agent_session.graph_checkpoint_id IS '最近成功发布的 ReactAgent 图检查点';

-- Agent 账号只有一个平台身份；断开时保留身份并清除令牌密文。
CREATE TABLE IF NOT EXISTS agent_platform_binding (
    agent_account_id text PRIMARY KEY,
    tenant_id text NOT NULL,
    identity_id uuid NOT NULL,
    subject text NOT NULL,
    display_name text NOT NULL,
    credential_id uuid,
    expires_at timestamptz,
    encrypted_token text,
    version bigint NOT NULL CHECK (version > 0),
    CHECK ((credential_id IS NULL) = (encrypted_token IS NULL))
);
COMMENT ON COLUMN agent_platform_binding.agent_account_id IS '认证后的本地 Agent 账号标识';
COMMENT ON COLUMN agent_platform_binding.tenant_id IS '已验证的指标平台租户标识';
COMMENT ON COLUMN agent_platform_binding.identity_id IS '首次绑定确定的指标平台账号标识';
COMMENT ON COLUMN agent_platform_binding.subject IS '最近验签的平台登录名';
COMMENT ON COLUMN agent_platform_binding.display_name IS '用于账号设置展示的平台账号名称';
COMMENT ON COLUMN agent_platform_binding.credential_id IS '当前令牌在指标平台中的标识，断开时为空';
COMMENT ON COLUMN agent_platform_binding.expires_at IS '当前令牌到期时间，空值表示永不过期或断开';
COMMENT ON COLUMN agent_platform_binding.encrypted_token IS '后端认证加密后的静态令牌';
COMMENT ON COLUMN agent_platform_binding.version IS '防止并发绑定或轮换覆盖的版本';

-- 旧会话没有可靠的环境来源，保留空绑定供历史读取。
ALTER TABLE agent_session ADD COLUMN IF NOT EXISTS environment_id uuid;
COMMENT ON COLUMN agent_session.environment_id IS '创建时选定的指标平台环境标识；旧会话为空';

-- Git 建模会话使用独立绑定；历史行保留现有问答归属。
ALTER TABLE agent_session ADD COLUMN IF NOT EXISTS mode text NOT NULL DEFAULT 'QA' CHECK(mode IN ('QA','MODELING'));
ALTER TABLE agent_session ADD COLUMN IF NOT EXISTS request_key uuid;
ALTER TABLE agent_session ADD COLUMN IF NOT EXISTS repository text;
ALTER TABLE agent_session ADD COLUMN IF NOT EXISTS base_branch text;
ALTER TABLE agent_session ADD COLUMN IF NOT EXISTS base_sha text;
ALTER TABLE agent_session ADD COLUMN IF NOT EXISTS last_confirmed_sha text;
ALTER TABLE agent_session ADD COLUMN IF NOT EXISTS branch_ready boolean NOT NULL DEFAULT false;
COMMENT ON COLUMN agent_session.mode IS '环境问答或远程 Git 建模模式';
COMMENT ON COLUMN agent_session.request_key IS '建模会话创建请求的稳定标识';
COMMENT ON COLUMN agent_session.repository IS '创建时固定的远程建模仓库';
COMMENT ON COLUMN agent_session.base_branch IS '用户选择的任务起点分支';
COMMENT ON COLUMN agent_session.base_sha IS '任务起点的不可变提交';
COMMENT ON COLUMN agent_session.last_confirmed_sha IS '最近确认远端已保存的模型版本';
COMMENT ON COLUMN agent_session.branch_ready IS '任务分支是否已经成功创建';
CREATE UNIQUE INDEX IF NOT EXISTS agent_modeling_request ON agent_session(agent_key,request_key);

-- 数据库校验两类绑定及其不可变来源。
CREATE OR REPLACE FUNCTION agent_guard_session_environment() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.mode = 'MODELING' THEN
            IF NEW.environment_id IS NOT NULL OR NEW.repository IS NULL OR NEW.base_sha IS NULL
               OR NEW.request_key IS NULL OR NEW.base_branch IS NULL THEN
                RAISE EXCEPTION '建模会话缺少仓库绑定' USING ERRCODE = '23514';
            END IF;
        ELSIF NEW.environment_id IS NULL THEN
            RAISE EXCEPTION '新会话需要有效的指标平台环境' USING ERRCODE = '23514';
        END IF;
    ELSIF (NEW.environment_id,NEW.mode,NEW.repository,NEW.base_branch,NEW.base_sha,NEW.request_key)
          IS DISTINCT FROM (OLD.environment_id,OLD.mode,OLD.repository,OLD.base_branch,OLD.base_sha,OLD.request_key) THEN
        RAISE EXCEPTION '会话环境绑定不可修改' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE OR REPLACE TRIGGER agent_session_environment BEFORE INSERT OR UPDATE OF environment_id,mode,repository,base_branch,base_sha,request_key
    ON agent_session FOR EACH ROW EXECUTE FUNCTION agent_guard_session_environment();

-- 运行标识及关联数据。
CREATE TABLE IF NOT EXISTS agent_run (
    id varchar(36) PRIMARY KEY,
    session_id varchar(36) NOT NULL REFERENCES agent_session(id),
    turn_no integer NOT NULL,
    status text NOT NULL CHECK (status IN ('RUNNING','SUCCEEDED','FAILED')),
    failure text,
    started_at timestamptz NOT NULL DEFAULT now(),
    ended_at timestamptz,
    UNIQUE (session_id, turn_no)
);
ALTER TABLE agent_run ADD COLUMN IF NOT EXISTS lease_owner uuid;
ALTER TABLE agent_run ADD COLUMN IF NOT EXISTS lease_until timestamptz;
COMMENT ON COLUMN agent_run.lease_owner IS '负责执行本轮的实例启动 UUID';
COMMENT ON COLUMN agent_run.lease_until IS '数据库时钟上的运行租约截止时间';
COMMENT ON COLUMN agent_run.id IS '运行标识';
COMMENT ON COLUMN agent_run.session_id IS '所属会话';
COMMENT ON COLUMN agent_run.turn_no IS '会话内轮次';
COMMENT ON COLUMN agent_run.status IS '运行状态';
COMMENT ON COLUMN agent_run.failure IS '失败原因';
COMMENT ON COLUMN agent_run.started_at IS '开始时间';
COMMENT ON COLUMN agent_run.ended_at IS '结束时间';

-- 在远端写入前固定候选，使结果在实例退出后仍能核对。
-- 已原子执行的业务表迁移，避免同版本副本重启时重放 DDL。
CREATE TABLE IF NOT EXISTS agent_schema_history (checksum text PRIMARY KEY);
COMMENT ON COLUMN agent_schema_history.checksum IS '已成功应用的业务表脚本内容摘要';
CREATE TABLE IF NOT EXISTS agent_git_edit (
    session_id varchar(36) NOT NULL REFERENCES agent_session(id),
    run_id varchar(36) NOT NULL REFERENCES agent_run(id),
    assistant_seq integer NOT NULL,
    call_id text NOT NULL,
    parent_sha text NOT NULL,
    candidate_sha text NOT NULL,
    stamp text NOT NULL,
    paths text NOT NULL,
    state text NOT NULL CHECK(state IN ('PENDING','PUSHED','UNCHANGED','HEAD_CHANGED','NOT_SENT')),
    PRIMARY KEY(run_id, assistant_seq, call_id)
);
ALTER TABLE agent_git_edit ADD COLUMN IF NOT EXISTS active_sends integer NOT NULL DEFAULT 0;
COMMENT ON COLUMN agent_git_edit.active_sends IS '可能尚在传输中的比较推送次数；防止将迟到的远端成功误记为未送达';
COMMENT ON COLUMN agent_git_edit.session_id IS '目标任务分支所属会话';
COMMENT ON COLUMN agent_git_edit.run_id IS '提交操作的原始运行';
COMMENT ON COLUMN agent_git_edit.assistant_seq IS '发起编辑的助手消息序号';
COMMENT ON COLUMN agent_git_edit.call_id IS '助手消息内的工具调用身份';
COMMENT ON COLUMN agent_git_edit.parent_sha IS '原文读取及推送比较的父提交';
COMMENT ON COLUMN agent_git_edit.candidate_sha IS '候选提交或无需修改时的原提交';
COMMENT ON COLUMN agent_git_edit.stamp IS '重建 Git 作者与提交时间所用的固定 UTC 时间';
COMMENT ON COLUMN agent_git_edit.paths IS '发生修改的仓库相对路径 JSON 数组';
COMMENT ON COLUMN agent_git_edit.state IS '远端写入等待核对或最终结果';
ALTER TABLE agent_git_edit ADD COLUMN IF NOT EXISTS send_until timestamptz;
ALTER TABLE agent_git_edit ADD COLUMN IF NOT EXISTS awaiting_comparison boolean NOT NULL DEFAULT false;
COMMENT ON COLUMN agent_git_edit.send_until IS '发送观察期截止时间；截止本身不判定远端结果';
COMMENT ON COLUMN agent_git_edit.awaiting_comparison IS '已终结运行的候选，等待与用户后续修改在同一父提交上的比较结果';
CREATE UNIQUE INDEX IF NOT EXISTS agent_git_one_writer ON agent_git_edit(session_id)
    WHERE state='PENDING' AND NOT awaiting_comparison;
DROP INDEX IF EXISTS agent_git_one_pending;
-- 所属运行及关联数据。
CREATE TABLE IF NOT EXISTS agent_message (
    id bigint GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    run_id varchar(36) NOT NULL REFERENCES agent_run(id),
    seq integer NOT NULL,
    payload jsonb NOT NULL,
    UNIQUE (run_id, seq)
);
COMMENT ON COLUMN agent_message.run_id IS '所属运行';
COMMENT ON COLUMN agent_message.id IS '供 MyBatis-Plus 使用的消息主键';
COMMENT ON COLUMN agent_message.seq IS '运行内消息顺序';
COMMENT ON COLUMN agent_message.payload IS '完整角色消息，包含内容、工具调用及结果';

-- 压缩只更新模型视图，不替换原始聊天消息。
CREATE TABLE IF NOT EXISTS agent_context_checkpoint (
    session_id varchar(36) PRIMARY KEY REFERENCES agent_session(id),
    through_turn integer NOT NULL CHECK (through_turn > 0),
    summary text NOT NULL,
    format_version integer NOT NULL,
    FOREIGN KEY (session_id, through_turn) REFERENCES agent_run(session_id, turn_no)
);
COMMENT ON COLUMN agent_context_checkpoint.session_id IS '所属会话';
COMMENT ON COLUMN agent_context_checkpoint.through_turn IS '摘要覆盖的最后一个成功轮次';
COMMENT ON COLUMN agent_context_checkpoint.summary IS '仅供模型参考的会话摘要';
COMMENT ON COLUMN agent_context_checkpoint.format_version IS '摘要格式版本';

-- 标记模型已经见过的资产部署版本，覆盖后续依赖该历史的成功轮次及压缩摘要。
ALTER TABLE agent_run ADD COLUMN IF NOT EXISTS asset_build_id uuid;
ALTER TABLE agent_run ADD COLUMN IF NOT EXISTS asset_context_format integer;
COMMENT ON COLUMN agent_run.asset_context_format IS '模型所见资产材料的格式版本；已有构建标识但缺少版本的旧回答可能包含 Git 来源';
ALTER TABLE agent_context_checkpoint ADD COLUMN IF NOT EXISTS asset_build_id uuid;
COMMENT ON COLUMN agent_run.asset_build_id IS '本轮回答使用的指标平台构建标识，包括从历史继承的资产证据';
COMMENT ON COLUMN agent_context_checkpoint.asset_build_id IS '摘要可能含有的资产证据对应的构建标识，无资产来源时为空';

ALTER TABLE agent_run ADD COLUMN IF NOT EXISTS steer_close_reason text;
COMMENT ON COLUMN agent_run.steer_close_reason IS '运行中关闭补充入口的原因；终态由 status 派生';

CREATE TABLE IF NOT EXISTS agent_run_steer (
    id bigint GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    run_id varchar(36) NOT NULL REFERENCES agent_run(id),
    client_message_id varchar(36) NOT NULL,
    message text NOT NULL,
    message_seq integer,
    received_at timestamptz NOT NULL DEFAULT now(),
    UNIQUE (run_id, client_message_id),
    UNIQUE (run_id, message_seq),
    FOREIGN KEY (run_id, message_seq) REFERENCES agent_message(run_id, seq)
);
CREATE INDEX IF NOT EXISTS agent_run_steer_unread_idx
    ON agent_run_steer (run_id, id) WHERE message_seq IS NULL;
COMMENT ON COLUMN agent_run_steer.id IS '按目标 Run 行锁分配的接收顺序';
COMMENT ON COLUMN agent_run_steer.run_id IS '补充所属运行';
COMMENT ON COLUMN agent_run_steer.client_message_id IS '客户端幂等 UUID';
COMMENT ON COLUMN agent_run_steer.message IS '未经改写的用户补充';
COMMENT ON COLUMN agent_run_steer.message_seq IS '纳入后的真实消息序号';
COMMENT ON COLUMN agent_run_steer.received_at IS '收件时间';

-- 固定用户的每个 Agent 只有一份跨会话记忆正文，无分片或条目表。
CREATE TABLE IF NOT EXISTS agent_memory (
    agent_key text PRIMARY KEY,
    content text NOT NULL CHECK (octet_length(content) <= 2000),
    revision bigint NOT NULL CHECK (revision > 0)
);
COMMENT ON COLUMN agent_memory.agent_key IS '由运行所属会话推导的 Agent 标识';
COMMENT ON COLUMN agent_memory.content IS '整段长期记忆原文';
COMMENT ON COLUMN agent_memory.revision IS '正文发生变化时递增的版本';

-- 仅新建的 Run 初始化统计，旧运行没有可靠用量，不回填为零。
CREATE TABLE IF NOT EXISTS agent_run_usage (
    run_id varchar(36) PRIMARY KEY REFERENCES agent_run(id) ON DELETE CASCADE,
    business_calls bigint NOT NULL DEFAULT 0,
    summary_calls bigint NOT NULL DEFAULT 0,
    input_tokens bigint,
    output_tokens bigint,
    input_reported_calls bigint NOT NULL DEFAULT 0,
    output_reported_calls bigint NOT NULL DEFAULT 0
);
COMMENT ON COLUMN agent_run_usage.run_id IS '统计所属的会话轮次 Run';
COMMENT ON COLUMN agent_run_usage.business_calls IS '已发起的业务模型调用次数，含未完成的调用';
COMMENT ON COLUMN agent_run_usage.summary_calls IS '已发起的摘要模型调用次数，含未完成的调用';
COMMENT ON COLUMN agent_run_usage.input_tokens IS '已上报调用的实际输入 token 合计，尚无报告时为 NULL';
COMMENT ON COLUMN agent_run_usage.output_tokens IS '已上报调用的实际输出 token 合计，尚无报告时为 NULL';
COMMENT ON COLUMN agent_run_usage.input_reported_calls IS '已取得实际输入 token 数的模型调用次数';
COMMENT ON COLUMN agent_run_usage.output_reported_calls IS '已取得实际输出 token 数的模型调用次数';

-- 所有写入入口共用行级审计。保留创建时间和首次删除时间，恢复时清除删除时间。
CREATE OR REPLACE FUNCTION agent_stamp_audit() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.update_at := clock_timestamp();
    IF TG_OP = 'INSERT' THEN
        NEW.create_at := NEW.update_at;
    ELSE
        NEW.create_at := OLD.create_at;
        NEW.tenent_id := OLD.tenent_id;
    END IF;
    IF NOT NEW.is_deleted THEN
        NEW.delete_at := NULL;
    ELSIF TG_OP = 'UPDATE' AND OLD.is_deleted THEN
        NEW.delete_at := OLD.delete_at;
    ELSE
        NEW.delete_at := NEW.update_at;
    END IF;
    RETURN NEW;
END;
$$;

DO $$
DECLARE
    business_table regclass;
    needs_history boolean;
    legacy record;
BEGIN
    -- 原地改名以保留历史时间及其约束，重复启动时跳过已迁移的列。
    FOR legacy IN SELECT * FROM (VALUES
        ('agent_session'::regclass, 'created_at', 'create_at'),
        ('agent_session'::regclass, 'updated_at', 'update_at'),
        ('agent_context_checkpoint'::regclass, 'updated_at', 'update_at')
    ) AS old_column(relation, old_name, new_name) LOOP
        IF EXISTS (SELECT 1 FROM pg_attribute WHERE attrelid = legacy.relation
                   AND attname = legacy.old_name AND NOT attisdropped) THEN
            EXECUTE format('ALTER TABLE %s RENAME COLUMN %I TO %I',
                           legacy.relation, legacy.old_name, legacy.new_name);
        END IF;
    END LOOP;

    FOREACH business_table IN ARRAY ARRAY[
        'agent_session'::regclass, 'agent_run'::regclass, 'agent_message'::regclass,
        'agent_context_checkpoint'::regclass, 'agent_run_steer'::regclass,
        'agent_memory'::regclass, 'agent_run_usage'::regclass, 'agent_platform_binding'::regclass,
        'agent_account'::regclass, 'agent_git_edit'::regclass, 'agent_schema_history'::regclass
    ] LOOP
        SELECT NOT EXISTS (SELECT 1 FROM pg_attribute WHERE attrelid = business_table
                           AND attname = 'create_at' AND NOT attisdropped) INTO needs_history;
        EXECUTE format('ALTER TABLE %s
            ADD COLUMN IF NOT EXISTS is_deleted boolean NOT NULL DEFAULT false,
            ADD COLUMN IF NOT EXISTS create_at timestamptz NOT NULL DEFAULT now(),
            ADD COLUMN IF NOT EXISTS update_at timestamptz NOT NULL DEFAULT now(),
            ADD COLUMN IF NOT EXISTS delete_at timestamptz,
            ADD COLUMN IF NOT EXISTS tenent_id bigint NOT NULL DEFAULT 1', business_table);

        -- 优先采用已记录的业务时间；无原始时间的旧行以迁移时间作为审计起点。
        IF needs_history THEN
            CASE business_table
                WHEN 'agent_run'::regclass THEN
                    UPDATE agent_run SET create_at = started_at, update_at = coalesce(ended_at, started_at);
                WHEN 'agent_run_steer'::regclass THEN
                    UPDATE agent_run_steer SET create_at = received_at, update_at = received_at;
                WHEN 'agent_context_checkpoint'::regclass THEN
                    UPDATE agent_context_checkpoint SET create_at = update_at;
                ELSE NULL;
            END CASE;
        END IF;

        EXECUTE format('COMMENT ON COLUMN %s.is_deleted IS %L', business_table, '逻辑删除标记，true 表示该行已标记删除');
        EXECUTE format('COMMENT ON COLUMN %s.create_at IS %L', business_table, '记录创建时间，旧数据使用最早可追溯时间');
        EXECUTE format('COMMENT ON COLUMN %s.update_at IS %L', business_table, '记录最近一次写入时间');
        EXECUTE format('COMMENT ON COLUMN %s.delete_at IS %L', business_table, '本次逻辑删除时间，未删除或已恢复时为空');
        EXECUTE format('COMMENT ON COLUMN %s.tenent_id IS %L', business_table, '记录所属租户标识，当前单用户部署默认使用 1');
        EXECUTE format('CREATE OR REPLACE TRIGGER agent_row_audit BEFORE INSERT OR UPDATE ON %s
                        FOR EACH ROW EXECUTE FUNCTION agent_stamp_audit()', business_table);
    END LOOP;
END;
$$;
