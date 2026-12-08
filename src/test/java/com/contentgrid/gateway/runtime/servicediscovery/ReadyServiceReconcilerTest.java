package com.contentgrid.gateway.runtime.servicediscovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.argumentSet;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import com.contentgrid.gateway.runtime.servicediscovery.ReadyServiceReconciler.ReadyService;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServiceBuilder;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cloud.kubernetes.commons.discovery.DefaultKubernetesServiceInstance;

@ExtendWith(MockitoExtension.class)
class ReadyServiceReconcilerTest {

    private static final Service ORIGINAL = service("uid-1", "1");
    private static final Service UPDATED = service("uid-1", "2");
    private static final Service RECREATED = service("uid-2", "5");

    @Mock
    private ServiceAddedHandler added;
    @Mock
    private ServiceDeletedHandler deleted;
    private ReadyServiceReconciler reconciler;

    @BeforeEach
    void setUp() {
        reconciler = new ReadyServiceReconciler(ReadyServiceReconcilerTest::instanceOf, added, deleted);
    }

    @AfterEach
    void noOtherHandlerCalls() {
        verifyNoMoreInteractions(added, deleted);
    }

    static Stream<Arguments> nothingChanges() {
        return Stream.of(
                argumentSet("absent service", null, null, true),
                argumentSet("service without ready endpoint", null, ORIGINAL, false),
                argumentSet("unchanged resourceVersion", ready(ORIGINAL), ORIGINAL, true));
    }

    @ParameterizedTest
    @MethodSource
    void nothingChanges(ReadyService previous, Service service, boolean hasReadyEndpoint) {
        assertThat(reconciler.reconcile(previous, service, hasReadyEndpoint)).isSameAs(previous);
    }

    static Stream<Arguments> previousIsDeleted() {
        return Stream.of(
                argumentSet("service removed", null, true),
                argumentSet("service lost its ready endpoints", ORIGINAL, false));
    }

    @ParameterizedTest
    @MethodSource
    void previousIsDeleted(Service service, boolean hasReadyEndpoint) {
        assertThat(reconciler.reconcile(ready(ORIGINAL), service, hasReadyEndpoint)).isNull();

        verify(deleted).handleServiceDeleted(instanceOf(ORIGINAL));
    }

    static Stream<Arguments> currentIsAdded() {
        return Stream.of(
                argumentSet("service added", null, ORIGINAL),
                argumentSet("service updated", ORIGINAL, UPDATED)
        );
    }

    @ParameterizedTest
    @MethodSource
    void currentIsAdded(Service previousService, Service currentService) {
        assertThat(reconciler.reconcile(ready(previousService), currentService, true)).isEqualTo(ready(currentService));

        verify(added).handleServiceAdded(instanceOf(currentService));
    }

    @Test
    void recreatedServiceDeletesThePreviousInstanceFirst() {
        assertThat(reconciler.reconcile(ready(ORIGINAL), RECREATED, true)).isEqualTo(ready(RECREATED));

        var order = inOrder(deleted, added);
        order.verify(deleted).handleServiceDeleted(instanceOf(ORIGINAL));
        order.verify(added).handleServiceAdded(instanceOf(RECREATED));
    }

    private static Service service(String uid, String resourceVersion) {
        return new ServiceBuilder()
                .withNewMetadata().withName("my-service").withUid(uid).withResourceVersion(resourceVersion).endMetadata()
                .build();
    }

    private static ReadyService ready(Service service) {
        if (service == null) {
            return null;
        }
        return new ReadyService(instanceOf(service), service.getMetadata().getResourceVersion());
    }

    private static DefaultKubernetesServiceInstance instanceOf(Service service) {
        return new DefaultKubernetesServiceInstance(service.getMetadata().getUid(), service.getMetadata().getName(),
                service.getMetadata().getName(), 80, Map.of(), false, "test-namespace", null, Map.of());
    }
}
