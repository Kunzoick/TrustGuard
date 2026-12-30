package com.trustguard.risk;

import java.util.Set;
import java.util.UUID;

import com.trustguard.shared.domain.ProjectId;
import com.trustguard.shared.domain.TenantId;
import com.trustguard.shared.enums.Capability;
import com.trustguard.shared.enums.Environment;
import com.trustguard.tenant.context.TenantContext;

/**
 * Builds tenant contexts for unit tests that live in service packages. Rule 4.3 confines the constructor call to
 * packages outside service and repository, so the call sits here and nowhere else in the risk tests.
 */
public final class RiskTestContexts {

    private RiskTestContexts() {
    }

    public static TenantContext of(TenantId tenantId) {
        return new TenantContext(tenantId, new ProjectId(UUID.randomUUID().toString()), "test-key-id",
                Environment.PRODUCTION, Set.of(Capability.CHECK), 1);
    }
}