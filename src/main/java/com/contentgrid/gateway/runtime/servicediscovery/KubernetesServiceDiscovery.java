package com.contentgrid.gateway.runtime.servicediscovery;

import com.contentgrid.gateway.runtime.config.kubernetes.KubernetesLabels;
import io.fabric8.kubernetes.api.model.LabelSelector;
import io.fabric8.kubernetes.api.model.LabelSelectorBuilder;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.discovery.v1.Endpoint;
import io.fabric8.kubernetes.api.model.discovery.v1.EndpointConditions;
import io.fabric8.kubernetes.api.model.discovery.v1.EndpointSlice;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.informers.ResourceEventHandler;
import io.fabric8.kubernetes.client.informers.SharedIndexInformer;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.kubernetes.fabric8.loadbalancer.Fabric8ServiceInstanceMapper;

@Slf4j
@RequiredArgsConstructor
public class KubernetesServiceDiscovery implements ServiceDiscovery, AutoCloseable {

    private static final String SERVICE_NAME_LABEL = "kubernetes.io/service-name";
    private static final String INDEX_SERVICE_BY_NAME = "service-by-name";
    private static final String INDEX_SLICE_BY_SERVICE_NAME = "slice-by-service-name";

    private static final LabelSelector selector = new LabelSelectorBuilder()
            .addToMatchLabels(KubernetesLabels.CONTENTGRID_SERVICETYPE, "api")
            .build();

    private final KubernetesClient client;
    private final String namespace;
    private final Duration resyncInterval;

    private final ServiceAddedHandler serviceAddedHandler;
    private final ServiceDeletedHandler serviceDeletedHandler;

    private final Fabric8ServiceInstanceMapper mapper;

    private SharedIndexInformer<Service> serviceInformer;
    private SharedIndexInformer<EndpointSlice> endpointSliceInformer;

    private final Object lock = new Object();
    private final Map<String, ReadyService> readyServices = new HashMap<>();

    private record ReadyService(ServiceInstance instance, String resourceVersion) {}

    // TODO this should by a bean-init method
    @Override
    public void discoverApis() {
        this.endpointSliceInformer = client.discovery().v1()
                .endpointSlices()
                .inNamespace(namespace)
                .withLabelSelector(selector)
                .runnableInformer(resyncInterval.toMillis())
                .addIndexers(Map.of(INDEX_SLICE_BY_SERVICE_NAME, slice -> serviceNameOf(slice).map(List::of).orElse(List.of())))
                .addEventHandler(new ReconcilingEventHandler<>(KubernetesServiceDiscovery::serviceNameOf));

        this.serviceInformer = client.services()
                .inNamespace(namespace)
                .withLabelSelector(selector)
                .runnableInformer(resyncInterval.toMillis())
                .addIndexers(Map.of(INDEX_SERVICE_BY_NAME, service -> List.of(service.getMetadata().getName())))
                .addEventHandler(new ReconcilingEventHandler<>(service -> Optional.of(service.getMetadata().getName())));

        this.endpointSliceInformer.run();
        this.serviceInformer.run();
    }

    private void reconcile(String serviceName) {
        synchronized (lock) {
            var service = serviceInformer.getIndexer().byIndex(INDEX_SERVICE_BY_NAME, serviceName).stream().findFirst();
            var previous = readyServices.get(serviceName);

            if (service.isEmpty() || !hasReadyEndpoint(serviceName)) {
                if (previous != null) {
                    readyServices.remove(serviceName);
                    serviceDeletedHandler.handleServiceDeleted(previous.instance());
                    log.info("{} deleted", previous.instance());
                }
                return;
            }

            var resourceVersion = service.get().getMetadata().getResourceVersion();
            if (previous != null && previous.resourceVersion().equals(resourceVersion)) {
                return;
            }

            var instance = mapper.map(service.get());
            // a Service recreated under the same name has a new UID
            if (previous != null && !Objects.equals(previous.instance().getInstanceId(), instance.getInstanceId())) {
                serviceDeletedHandler.handleServiceDeleted(previous.instance());
            }
            readyServices.put(serviceName, new ReadyService(instance, resourceVersion));
            serviceAddedHandler.handleServiceAdded(instance);
            log.info("{} discovered", instance);
        }
    }

    private boolean hasReadyEndpoint(String serviceName) {
        return endpointSliceInformer.getIndexer().byIndex(INDEX_SLICE_BY_SERVICE_NAME, serviceName).stream()
                .map(EndpointSlice::getEndpoints)
                .filter(Objects::nonNull)
                .flatMap(List::stream)
                .anyMatch(KubernetesServiceDiscovery::isReady);
    }

    private static boolean isReady(Endpoint endpoint) {
        // A missing ready condition means ready, see the EndpointConditions API docs
        return Optional.ofNullable(endpoint.getConditions())
                .map(EndpointConditions::getReady)
                .orElse(true);
    }

    private static Optional<String> serviceNameOf(EndpointSlice slice) {
        return Optional.ofNullable(slice.getMetadata().getLabels().get(SERVICE_NAME_LABEL));
    }

    @RequiredArgsConstructor
    private class ReconcilingEventHandler<T> implements ResourceEventHandler<T> {

        private final Function<T, Optional<String>> serviceNameMapper;

        @Override
        public void onAdd(T obj) {
            serviceNameMapper.apply(obj).ifPresent(KubernetesServiceDiscovery.this::reconcile);
        }

        @Override
        public void onUpdate(T oldObj, T newObj) {
            serviceNameMapper.apply(newObj).ifPresent(KubernetesServiceDiscovery.this::reconcile);
        }

        @Override
        public void onDelete(T obj, boolean deletedFinalStateUnknown) {
            serviceNameMapper.apply(obj).ifPresent(KubernetesServiceDiscovery.this::reconcile);
        }
    }

    @Override
    public void close() {
        if (this.serviceInformer != null) {
            this.serviceInformer.close();
        }
        if (this.endpointSliceInformer != null) {
            this.endpointSliceInformer.close();
        }
    }
}
