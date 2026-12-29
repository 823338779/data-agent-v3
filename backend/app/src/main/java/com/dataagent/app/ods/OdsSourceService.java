package com.dataagent.app.ods;

import com.dataagent.app.account.AccountService;
import com.dataagent.app.account.TokenCipher;
import com.dataagent.model.account.AccountException;
import com.dataagent.model.ods.*;
import com.dataagent.persistence.entity.OdsDataSourceEntity;
import com.dataagent.persistence.service.OdsDataSourcePersistenceService;
import com.dataagent.tool.ods.*;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Service
@RequiredArgsConstructor
public class OdsSourceService implements OdsSourceResolver {
    private final OdsDataSourcePersistenceService sources;
    private final AccountService accounts;
    private final TokenCipher cipher;
    private final StarRocksConnections connections;

    public List<OdsSourceView> list(UUID userId) {
        return sources.listOwned(userId).stream().map(this::view).toList();
    }

    @Transactional
    public OdsSourceView create(UUID userId, OdsSourceInput input) {
        accounts.lock(userId);
        OdsDataSourceEntity row = new OdsDataSourceEntity();
        row.setId(UUID.randomUUID());
        row.setUserId(userId);
        saveFields(row, input);
        sources.insertOwned(row);
        return view(sources.findOwned(userId, row.getId()));
    }

    @Transactional
    public OdsSourceView update(UUID userId, UUID id, OdsSourceInput input) {
        accounts.lock(userId);
        OdsDataSourceEntity row = editing(userId, id, input.expectedVersion());
        saveFields(row, input);
        if (!sources.updateOwned(row, input.expectedVersion())) throw conflict();
        return view(sources.findOwned(userId, id));
    }

    @Transactional
    public void delete(UUID userId, UUID id, long expectedVersion) {
        accounts.lock(userId);
        editing(userId, id, expectedVersion);
        if (!sources.deleteOwned(userId, id, expectedVersion)) throw conflict();
    }

    public OdsTestResult test(UUID userId, OdsSourceInput input) {
        OdsDataSourceEntity saved = input.id() == null ? null : editing(userId, input.id(), input.expectedVersion());
        String password = passwordToSet(saved, input);
        if (password == null) password = savedPassword(saved);
        OdsConnection settings = new OdsConnection(input.host(), input.port(), input.schema(), input.username(), password);
        try (Connection db = connections.open(settings);
                Statement statement = db.createStatement();
                ResultSet tables = statement.executeQuery("SHOW TABLES")) {
            long count = 0;
            while (tables.next()) count++;
            return new OdsTestResult(count);
        } catch (OdsException error) {
            throw new AccountException(400, error.code(), error.getMessage());
        } catch (SQLException error) {
            throw new AccountException(400, "ODS_CONNECT_FAILED", "上游数据源连接测试失败");
        }
    }

    @Override
    public Connection open(UUID userId, OdsSelection selection) {
        return connections.open(resolve(userId, selection));
    }

    public OdsConnection resolve(UUID userId, OdsSelection selection) {
        OdsDataSourceEntity row = sources.findOwned(userId, selection.dataSourceId());
        if (row == null || row.getScopeVersion() != selection.scopeVersion()) {
            throw new OdsException("ODS_SOURCE_INVALID", "上游数据源已变更或删除，请在新会话中选择数据源");
        }
        return new OdsConnection(row.getHost(), row.getPort(), row.getSchemaName(), row.getUsername(), savedPassword(row));
    }

    @Override
    public boolean current(UUID userId, OdsSelection selection) {
        OdsDataSourceEntity row = sources.findOwned(userId, selection.dataSourceId());
        return row != null && row.getScopeVersion() == selection.scopeVersion();
    }

    private OdsDataSourceEntity editing(UUID userId, UUID id, Long expectedVersion) {
        OdsDataSourceEntity row = sources.findOwned(userId, id);
        if (row == null) throw new AccountException(404, "ODS_NOT_FOUND", "找不到该数据源");
        if (!row.getConfigVersion().equals(expectedVersion)) throw conflict();
        return row;
    }

    private AccountException conflict() {
        return new AccountException(409, "ODS_VERSION_CONFLICT", "数据源已被修改，请刷新后重试");
    }

    private void saveFields(OdsDataSourceEntity row, OdsSourceInput input) {
        if (input.name() == null || input.name().isBlank()) {
            throw new AccountException(400, "ODS_NAME_REQUIRED", "请填写数据源名称");
        }
        String name = input.name().strip();
        if (sources.listOwned(row.getUserId()).stream()
                .anyMatch(other -> other.getName().equals(name) && !other.getId().equals(row.getId()))) {
            throw new AccountException(409, "ODS_NAME_EXISTS", "已有同名数据源");
        }
        String password = passwordToSet(row, input);
        if (password != null) {
            // 表中 NULL 仅用于已删除的数据源，空字符串表示不使用密码。
            row.setPasswordCiphertext(password.isEmpty() ? "" : cipher.encrypt(row.getUserId(), password));
        }
        row.setName(name);
        row.setHost(input.host().toLowerCase(Locale.ROOT));
        row.setPort(input.port());
        row.setSchemaName(input.schema());
        row.setUsername(input.username());
    }

    private String savedPassword(OdsDataSourceEntity row) {
        String ciphertext = row.getPasswordCiphertext();
        return ciphertext.isEmpty() ? "" : cipher.decrypt(row.getUserId(), ciphertext);
    }

    // 测试和保存共用同一规则。返回 null 表示沿用原密码，空字符串表示使用空密码。
    private String passwordToSet(OdsDataSourceEntity saved, OdsSourceInput input) {
        if (input.username() == null || input.username().isBlank()) {
            throw new AccountException(400, "ODS_USERNAME_REQUIRED", "请填写数据库用户名");
        }
        try {
            connections.validate(input.host(), input.port(), input.schema());
        } catch (OdsException failure) {
            throw new AccountException(400, failure.code(), failure.getMessage());
        }
        if (input.useEmptyPassword()) return "";
        if (StringUtils.hasLength(input.password())) return input.password();
        boolean sameTarget = saved != null && input.host().equalsIgnoreCase(saved.getHost())
                && saved.getPort() == input.port() && input.username().equals(saved.getUsername());
        return sameTarget ? null : "";
    }

    private OdsSourceView view(OdsDataSourceEntity row) {
        return new OdsSourceView(row.getId(), row.getName(), row.getHost(), row.getPort(), row.getSchemaName(),
                row.getUsername(), StringUtils.hasLength(row.getPasswordCiphertext()), row.getConfigVersion(), row.getScopeVersion());
    }
}
