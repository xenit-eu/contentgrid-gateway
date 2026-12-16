package com.contentgrid.gateway.runtime.servicediscovery;

import io.fabric8.kubernetes.api.model.Service;
import java.util.Objects;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.kubernetes.commons.loadbalancer.KubernetesServiceInstanceMapper;

@Slf4j
@RequiredArgsConstructor
class ReadyServiceReconciler {

    private final KubernetesServiceInstanceMapper<Service> mapper;
    private final ServiceAddedHandler serviceAddedHandler;
    private final ServiceDeletedHandler serviceDeletedHandler;

    record ReadyService(ServiceInstance instance, String resourceVersion) {}

    ReadyService reconcile(ReadyService previous, @Nullable Service current, boolean hasReadyEndpoint) {
        if (current == null || !hasReadyEndpoint) {
            if (previous != null) {
                serviceDeletedHandler.handleServiceDeleted(previous.instance());
                log.info("{} deleted", previous.instance());
            }
            return null;
        }

        var resourceVersion = current.getMetadata().getResourceVersion();
        if (previous != null && previous.resourceVersion().equals(resourceVersion)) {
            return previous;
        }

        var instance = mapper.map(current);
        // a Service recreated under the same name has a new UID
        if (previous != null && !Objects.equals(previous.instance().getInstanceId(), instance.getInstanceId())) {
            serviceDeletedHandler.handleServiceDeleted(previous.instance());
        }
        serviceAddedHandler.handleServiceAdded(instance);
        log.info("{} discovered", instance);
        return new ReadyService(instance, resourceVersion);
    }
}
