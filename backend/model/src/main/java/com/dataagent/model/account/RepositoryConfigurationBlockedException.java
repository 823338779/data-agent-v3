package com.dataagent.model.account;

import com.dataagent.model.account.RepositoryConfigurationBlocker;
import com.dataagent.model.account.AccountException;
import lombok.Getter;
import lombok.experimental.Accessors;
import java.util.List;

@Getter
@Accessors(fluent = true)
public final class RepositoryConfigurationBlockedException extends AccountException {
    private final List<RepositoryConfigurationBlocker> blockers;

    public RepositoryConfigurationBlockedException(String code, String message, List<RepositoryConfigurationBlocker> blockers) {
        super(409, code, message);
        this.blockers = List.copyOf(blockers);
    }
}
