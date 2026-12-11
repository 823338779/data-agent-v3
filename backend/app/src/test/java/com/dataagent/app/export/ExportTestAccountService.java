package com.dataagent.app.export;

import com.dataagent.app.account.AccountService;
import java.util.UUID;

final class ExportTestAccountService extends AccountService {
    ExportTestAccountService() {
        super(null, null, null, null, null, null, null, null);
    }

    @Override
    public String platformToken(UUID userId) {
        return "token";
    }
}
