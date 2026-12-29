package com.dataagent.app.ods;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.dataagent.model.ods.OdsConnection;
import com.dataagent.model.ods.OdsSelection;
import java.util.UUID;

final class FixtureOdsSourceService extends OdsSourceService {
    private final UUID owner;
    private final OdsSelection selection;
    private final OdsConnection reader;
    boolean current = true;

    FixtureOdsSourceService(StarRocksClient client, UUID owner, OdsSelection selection, OdsConnection reader) {
        super(null, null, null, client);
        this.owner = owner;
        this.selection = selection;
        this.reader = reader;
    }

    @Override public OdsConnection resolve(UUID user, OdsSelection request) {
        assertEquals(owner, user);
        assertEquals(selection, request);
        return reader;
    }

    @Override public boolean current(UUID user, OdsSelection request) {
        assertEquals(owner, user);
        assertEquals(selection, request);
        return current;
    }
}
