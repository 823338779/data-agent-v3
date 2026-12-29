package com.dataagent.app.ods;

import com.dataagent.model.account.AccountException;
import com.dataagent.model.ods.OdsBinding;
import com.dataagent.model.ods.OdsSelection;
import com.dataagent.persistence.entity.ChatSessionEntity;
import com.dataagent.persistence.entity.OdsDataSourceEntity;
import com.dataagent.persistence.service.ChatSessionPersistenceService;
import com.dataagent.persistence.service.OdsDataSourcePersistenceService;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class OdsBindingService {
    private final ChatSessionPersistenceService sessions;
    private final OdsDataSourcePersistenceService sources;

    @Transactional(propagation = Propagation.MANDATORY)
    public OdsBinding bind(ChatSessionEntity session, OdsSelection requested, boolean answering) {
        if (requested == null) {
            return view(session);
        }
        if (session.getOdsSourceId() != null) {
            OdsBinding bound = view(session);
            if (bound.invalid() || !bound.dataSourceId().equals(requested.dataSourceId())
                    || bound.scopeVersion() != requested.scopeVersion()) throw conflict();
            return bound;
        }
        if (answering) throw conflict();
        UUID userId = session.getUserId();
        OdsDataSourceEntity source = sources.findOwned(userId, requested.dataSourceId());
        if (source == null) throw new AccountException(404, "ODS_NOT_FOUND", "找不到该数据源");
        if (source.getScopeVersion() != requested.scopeVersion()
                || !sessions.bindOds(userId, session.getSessionId(), source.getId(), requested.scopeVersion())) throw conflict();
        return selected(source);
    }

    public OdsBinding view(ChatSessionEntity session) {
        if (session.getOdsSourceId() == null) return null;
        OdsDataSourceEntity source = sources.findOwned(session.getUserId(), session.getOdsSourceId());
        if (source == null || !source.getScopeVersion().equals(session.getOdsScopeVersion())) {
            return new OdsBinding(null, null, null, null, true);
        }
        return selected(source);
    }

    private OdsBinding selected(OdsDataSourceEntity source) {
        return new OdsBinding(source.getId(), source.getScopeVersion(), source.getName(), source.getSchemaName(), false);
    }

    private AccountException conflict() {
        return new AccountException(409, "ODS_BINDING_CONFLICT", "本会话的上游数据源或状态已变化，请刷新后核对");
    }
}
