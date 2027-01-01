package com.dataagent.app.sandbox;

import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.AssumeRoleRequest;
import software.amazon.awssdk.services.sts.model.AssumeRoleResponse;
import software.amazon.awssdk.services.sts.model.Credentials;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

public class SandboxStsStub implements InvocationHandler {
    private final List<AssumeRoleRequest> requests = new ArrayList<>();
    private final Instant expiration = Instant.parse("2027-01-01T06:00:00Z");

    public StsClient client() {
        return (StsClient) Proxy.newProxyInstance(
                StsClient.class.getClassLoader(),
                new Class<?>[]{StsClient.class},
                this);
    }

    public List<AssumeRoleRequest> requests() {
        return requests;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) {
        if ("assumeRole".equals(method.getName()) && args != null && args.length == 1
                && args[0] instanceof AssumeRoleRequest request) {
            requests.add(request);
            return AssumeRoleResponse.builder()
                    .credentials(Credentials.builder()
                            .accessKeyId("ASIA-TEST-KEY")
                            .secretAccessKey("test-secret-key")
                            .sessionToken("test-session-token")
                            .expiration(expiration)
                            .build())
                    .build();
        }
        if ("close".equals(method.getName())) {
            return null;
        }
        throw new UnsupportedOperationException(method.getName());
    }
}
