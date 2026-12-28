package com.dataagent.app.ods;

import com.dataagent.model.account.AccountPrincipal;
import com.dataagent.model.ods.OdsSourceInput;
import com.dataagent.model.ods.OdsSourceView;
import com.dataagent.model.ods.OdsTestResult;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/account/ods-data-sources")
public class OdsSourceController {
    private final OdsSourceService service;

    @GetMapping
    public ResponseEntity<List<OdsSourceView>> list(@AuthenticationPrincipal AccountPrincipal user) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.list(user.userId()));
    }

    @PostMapping
    public ResponseEntity<OdsSourceView> create(@AuthenticationPrincipal AccountPrincipal user,
            @RequestBody OdsSourceInput input) {
        return ResponseEntity.status(201).cacheControl(CacheControl.noStore()).body(service.create(user.userId(), input));
    }

    @PutMapping("/{id}")
    public ResponseEntity<OdsSourceView> update(@AuthenticationPrincipal AccountPrincipal user,
            @PathVariable UUID id, @RequestBody OdsSourceInput input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.update(user.userId(), id, input));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@AuthenticationPrincipal AccountPrincipal user,
            @PathVariable UUID id, @RequestParam long expectedVersion) {
        service.delete(user.userId(), id, expectedVersion);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping("/test")
    public ResponseEntity<OdsTestResult> test(@AuthenticationPrincipal AccountPrincipal user,
            @RequestBody OdsSourceInput input) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(service.test(user.userId(), input));
    }
}
