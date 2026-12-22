package com.contentgrid.gateway.runtime.servicediscovery;

import com.contentgrid.gateway.runtime.config.kubernetes.KubernetesLabels;
import com.contentgrid.gateway.runtime.servicediscovery.ReadyServiceReconciler.ReadyService;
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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import org.springframework.cloud.kubernetes.fabric8.loadbalancer.Fabric8ServiceInstanceMapper;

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

    private final ReadyServiceReconciler reconciler;
    private final Map<String, ReadyService> readyServices = new ConcurrentHashMap<>();

    private SharedIndexInformer<Service> serviceInformer;
    private SharedIndexInformer<EndpointSlice> endpointSliceInformer;


    public KubernetesServiceDiscovery(KubernetesClient client, String namespace, Duration resyncInterval,
            ServiceAddedHandler serviceAddedHandler, ServiceDeletedHandler serviceDeletedHandler,
            Fabric8ServiceInstanceMapper mapper) {
        this.client = client;
        this.namespace = namespace;
        this.resyncInterval = resyncInterval;
        this.reconciler = new ReadyServiceReconciler(mapper, serviceAddedHandler, serviceDeletedHandler);
    }

    // TODO this should by a bean-init method
    @Override
    public void discoverApis() {
        this.endpointSliceInformer = client.discovery().v1()
                .endpointSlices()
                .inNamespace(namespace)
                .withLabelSelector(selector)
                .runnableInformer(resyncInterval.toMillis())
                .addIndexers(Map.of(INDEX_SLICE_BY_SERVICE_NAME,
                        slice -> serviceNameOf(slice).map(List::of).orElse(List.of())))
                .addEventHandler(new ReconcilingEventHandler<>(KubernetesServiceDiscovery::serviceNameOf));

        this.serviceInformer = client.services()
                .inNamespace(namespace)
                .withLabelSelector(selector)
                .runnableInformer(resyncInterval.toMillis())
                .addIndexers(Map.of(INDEX_SERVICE_BY_NAME, service -> List.of(service.getMetadata().getName())))
                .addEventHandler(
                        new ReconcilingEventHandler<>(service -> Optional.of(service.getMetadata().getName())));

        this.endpointSliceInformer.run();
        this.serviceInformer.run();
    }

    private void reconcile(String serviceName) {
        readyServices.compute(serviceName, (name, previous) ->
                // The reconciler logic is separated from its concurrency guards so it can be tested directly
                // without needing to force race conditions to test certain cases.
                reconciler.reconcile(
                        previous,
                        serviceInformer.getIndexer().byIndex(INDEX_SERVICE_BY_NAME, name).stream()
                                .findFirst()
                                .orElse(null),
                        hasReadyEndpoint(name)));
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
