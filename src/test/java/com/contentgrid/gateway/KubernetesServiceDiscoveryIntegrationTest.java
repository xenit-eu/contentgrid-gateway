package com.contentgrid.gateway;

import static io.fabric8.kubernetes.client.Config.fromKubeconfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockOidcLogin;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.springSecurity;
import static org.testcontainers.shaded.org.awaitility.Awaitility.await;

import com.contentgrid.configuration.applications.ApplicationConfiguration.Keys;
import com.contentgrid.configuration.applications.ApplicationId;
import com.contentgrid.gateway.runtime.application.DeploymentId;
import com.contentgrid.gateway.runtime.application.ServiceCatalog;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.ConfigMapBuilder;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServiceBuilder;
import io.fabric8.kubernetes.api.model.ServicePortBuilder;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.api.model.discovery.v1.EndpointSliceBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.netty.resolver.HostsFileEntriesResolver;
import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatcher;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webtestclient.autoconfigure.AutoConfigureWebTestClient;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.gateway.config.HttpClientCustomizer;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.k3s.K3sContainer;
import org.testcontainers.shaded.org.awaitility.core.ConditionTimeoutException;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

@Slf4j
@Tag("integration")
@Testcontainers
public class KubernetesServiceDiscoveryIntegrationTest {

    @Container
    private static final K3sContainer K8S = new K3sContainer(DockerImageName.parse("rancher/k3s:latest"));

    @Container
    public static final GenericContainer<?> NGINX = new GenericContainer<>(DockerImageName.parse("docker.io/nginx"))
            .withCopyFileToContainer(MountableFile.forClasspathResource("fixtures/test.txt"),
                    "/usr/share/nginx/html/test")
            .withExposedPorts(80);

    @TestConfiguration
    public static class KindClientConfiguration {

        @Bean
        @Primary
        KubernetesClient testKubernetesClient() {
            return new KubernetesClientBuilder().withConfig(fromKubeconfig(K8S.getKubeConfigYaml())).build();
        }

        @Bean
        HttpClientCustomizer dnsResolverCustomizer() {
            return httpClient -> httpClient
                    .wiretap(true)
                    .resolver(nameResolverSpec ->
                            nameResolverSpec.hostsFileEntriesResolver((inetHost, resolvedAddressTypes) -> {
                                if (inetHost.endsWith(".default.svc.cluster.local")) {
                                    try {
                                        var containerHostIp = InetAddress.getByName(NGINX.getHost());
                                        log.info("DNS lookup '{}' (types:{}) -> {}", inetHost,
                                                resolvedAddressTypes, containerHostIp);
                                        return containerHostIp;
                                    } catch (UnknownHostException e) {
                                        throw new RuntimeException(e);
                                    }
                                }
                                return HostsFileEntriesResolver.DEFAULT.address(inetHost, resolvedAddressTypes);
                            }));

        }
    }

    @TestConfiguration
    public static class NoK8sAvailableClient {

        @Primary
        KubernetesClient testKubernetesClient() {
            return Mockito.mock(KubernetesClient.class, invocation -> {
                throw new RuntimeException("This is a mock and no methods should be called on it");
            });
        }
    }

    @Nested
    @Import(KindClientConfiguration.class)
    @SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
            "contentgrid.gateway.runtime-platform.enabled=true",
            "spring.main.cloud-platform=kubernetes",
            "servicediscovery.namespace=default",
            "servicediscovery.enabled=true"
    })
    @AutoConfigureWebTestClient
    public class HappyPathTest {

        @Autowired
        RouteLocator routeLocator;

        @Autowired
        ApplicationContext context;

        private WebTestClient webTestClient;

        @BeforeEach
        public void setup() {
            this.webTestClient = WebTestClient
                    .bindToApplicationContext(this.context)
                    // add Spring Security test Support
                    .apply(springSecurity())
                    .configureClient()
                    .responseTimeout(Duration.ofHours(1))
                    .build();
        }

        @Test
        public void testConfiguredServiceDiscoveryHappyPath() {
            var appId = ApplicationId.random();
            var deploymentId = DeploymentId.random();

            webTestClient
                    .mutateWith(mockOidcLogin())
                    .get()
                    .uri("https://{appId}.userapps.contentgrid.com/test", appId)
                    .header("Host", "%s.userapps.contentgrid.com".formatted(appId))
                    .exchange()
                    .expectStatus().is4xxClientError();

            Service service = new ServiceBuilder()
                    .withNewMetadata()
                    .withName("integration-test-dummy-service")
                    .withLabels(Map.of(
                            "app.kubernetes.io/managed-by", "contentgrid",
                            "app.contentgrid.com/service-type", "api",
                            "app.contentgrid.com/application-id", appId.toString(),
                            "app.contentgrid.com/deployment-id", deploymentId.toString(),
                            "authz.contentgrid.com/policy-package", "contentgrid.userapps.deployment%s"
                                    .formatted(deploymentId.toString().replace("-", ""))
                    ))
                    .endMetadata()
                    .withNewSpec()
                    // Swapping out the port to match the NGINX port, so we can reroute the request
                    .withPorts(new ServicePortBuilder().withPort(NGINX.getFirstMappedPort()).withName("http").build())
                    .withSelector(Map.of("app.contentgrid.com/deployment-id", deploymentId.toString()))
                    .endSpec()
                    .build();

            ConfigMap configMap = new ConfigMapBuilder()
                    .withNewMetadata()
                    .withName("app-" + UUID.randomUUID())
                    .withLabels(Map.of(
                            "app.kubernetes.io/managed-by", "contentgrid",
                            "app.contentgrid.com/service-type", "gateway",
                            "app.contentgrid.com/application-id", appId.toString()
                    ))
                    .endMetadata()
                    .addToData(Map.of(Keys.ROUTING_DOMAINS, "%s.userapps.contentgrid.com".formatted(appId)))
                    .build();

            try (KubernetesClient client = new KubernetesClientBuilder().withConfig(fromKubeconfig(K8S.getKubeConfigYaml()))
                    .build()) {
                client.resource(service).inNamespace("default").create();
                client.resource(deployment(deploymentId, true)).inNamespace("default").create();
                client.resource(configMap).inNamespace("default").create();
                log.info("Created k8s resources");
            }

            await()
                    .atMost(30, TimeUnit.SECONDS)
                    .pollInterval(1, TimeUnit.SECONDS)
                    .untilAsserted(() -> {
                        webTestClient
                                .mutateWith(mockOidcLogin())
                                .get()
                                .uri("https://{appId}.userapps.contentgrid.com/test", appId)
                                .header("Host", "%s.userapps.contentgrid.com".formatted(appId))
                                .exchange()
                                .expectStatus().is2xxSuccessful()
                                .expectBody(String.class)
                                .value(body -> assertThat(body).isEqualTo("Hello ContentGrid!"));
                    });
        }
    }

    @Nested
    @Import(NoK8sAvailableClient.class)
    @SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
            "spring.cloud.gateway.server.webflux.routes.0.id=example",
            "spring.cloud.gateway.server.webflux.routes.0.uri=http://example.com",
            "spring.cloud.gateway.server.webflux.routes.0.predicates.0=Path=/example/**",
            "opa.service.url=opa.example.com",
            "servicediscovery.namespace=default",
            "servicediscovery.enabled=false",
    })
    public class DisabledHappyPathTest {

        @Autowired
        private RouteLocator routeLocator;

        @Test
        public void testDisabledServiceDiscoveryHappyPath() {
            List<Route> routes = routeLocator.getRoutes().collectList().block();
            assertThat(routes).isNotNull();
            assertThat(routes.get(0).getUri().toString()).isEqualTo("http://example.com:80");
        }
    }

    @Nested
    @Import(KindClientConfiguration.class)
    @SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
            "contentgrid.gateway.runtime-platform.enabled=true",
            "spring.main.cloud-platform=kubernetes",
            "servicediscovery.namespace=resynctest",
            "servicediscovery.enabled=true",
            "servicediscovery.resync=1",

            // https://github.com/spring-cloud/spring-cloud-gateway/issues/2909
            "spring.cloud.gateway.server.webflux.default-filters=PreserveHostHeader"
    })
    @AutoConfigureWebTestClient
    public class ResyncTest {

        @Autowired
        ApplicationContext context;

        @Autowired
        ServiceCatalog serviceCatalog;

        @Test
        public void testNoDuplicateServicesAfterResync() {
            var appId = ApplicationId.random();
            var deploymentId = DeploymentId.random();

            Service service = new ServiceBuilder()
                    .withNewMetadata()
                    .withName("integration-test-dummy-service")
                    .withLabels(Map.of(
                            "app.kubernetes.io/managed-by", "contentgrid",
                            "app.contentgrid.com/service-type", "api",
                            "app.contentgrid.com/application-id", appId.toString(),
                            "app.contentgrid.com/deployment-id", deploymentId.toString(),
                            "authz.contentgrid.com/policy-package", "contentgrid.userapps.deployment%s"
                                    .formatted(deploymentId.toString().replace("-", ""))
                    ))
                    .endMetadata()
                    .withNewSpec()
                    .withPorts(new ServicePortBuilder().withPort(NGINX.getFirstMappedPort()).withName("http").build())
                    .withSelector(Map.of("app.contentgrid.com/deployment-id", deploymentId.toString()))
                    .endSpec()
                    .build();

            ConfigMap configMap = new ConfigMapBuilder()
                    .withNewMetadata()
                    .withName("app-" + UUID.randomUUID())
                    .withLabels(Map.of(
                            "app.kubernetes.io/managed-by", "contentgrid",
                            "app.contentgrid.com/service-type", "gateway",
                            "app.contentgrid.com/application-id", appId.toString()
                    ))
                    .endMetadata()
                    .addToData(Map.of(Keys.ROUTING_DOMAINS, "%s.userapps.contentgrid.com".formatted(appId)))
                    .build();

            try (KubernetesClient client = new KubernetesClientBuilder().withConfig(fromKubeconfig(K8S.getKubeConfigYaml()))
                    .build()) {
                client.resource(new NamespaceBuilder().withNewMetadata().withName("resynctest").endMetadata().build()).create();
                client.resource(service).inNamespace("resynctest").create();
                client.resource(deployment(deploymentId, true)).inNamespace("resynctest").create();
                client.resource(configMap).inNamespace("resynctest").create();
                log.info("Created k8s resources");
            }

            // Wait until the first service is registerd
            await()
                    .atMost(30, TimeUnit.SECONDS)
                    .pollInterval(1, TimeUnit.SECONDS)
                    .untilAsserted(() -> {
                        assertThat(serviceCatalog.findByApplicationId(appId)).hasSize(1);
                    });
            // Wait another 5 seconds, which should cause a few resyncs, and check that it doesn't make duplicate
            // services appear
            Assertions.assertThrows(ConditionTimeoutException.class, () ->
                    await()
                            .atMost(Duration.ofSeconds(5))
                            .until(() -> serviceCatalog.findByApplicationId(appId).size() > 1)
            );
        }
    }

    @Nested
    @Import(KindClientConfiguration.class)
    @SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
            "contentgrid.gateway.runtime-platform.enabled=true",
            "spring.main.cloud-platform=kubernetes",
            "servicediscovery.namespace=default",
            "servicediscovery.enabled=true",
            // OPA is configured but deliberately unreachable: a migrated app must skip it, so any OPA
            // call would fail to connect and the request would not be 2xx.
            "opa.service.url=http://opa.invalid:8181"
    })
    @AutoConfigureWebTestClient
    class MigratedAppSkipsOpaTest {

        @Autowired
        ApplicationContext context;

        private WebTestClient webTestClient;

        @BeforeEach
        void setup() {
            this.webTestClient = WebTestClient
                    .bindToApplicationContext(this.context)
                    .apply(springSecurity())
                    .configureClient()
                    .responseTimeout(Duration.ofHours(1))
                    .build();
        }

        @Test
        void serviceWithoutPolicyPackage_skipsOpaAndIsServed() {
            var appId = ApplicationId.random();
            var deploymentId = DeploymentId.random();

            // a Service WITHOUT the authz.contentgrid.com/policy-package label -> migrated to sidecar OPA
            Service service = new ServiceBuilder()
                    .withNewMetadata()
                    .withName("integration-test-migrated-service")
                    .withLabels(Map.of(
                            "app.kubernetes.io/managed-by", "contentgrid",
                            "app.contentgrid.com/service-type", "api",
                            "app.contentgrid.com/application-id", appId.toString(),
                            "app.contentgrid.com/deployment-id", deploymentId.toString()
                    ))
                    .endMetadata()
                    .withNewSpec()
                    .withPorts(new ServicePortBuilder().withPort(NGINX.getFirstMappedPort()).withName("http").build())
                    .withSelector(Map.of("app.contentgrid.com/deployment-id", deploymentId.toString()))
                    .endSpec()
                    .build();

            ConfigMap configMap = new ConfigMapBuilder()
                    .withNewMetadata()
                    .withName("app-" + UUID.randomUUID())
                    .withLabels(Map.of(
                            "app.kubernetes.io/managed-by", "contentgrid",
                            "app.contentgrid.com/service-type", "gateway",
                            "app.contentgrid.com/application-id", appId.toString()
                    ))
                    .endMetadata()
                    .addToData(Map.of(Keys.ROUTING_DOMAINS, "%s.userapps.contentgrid.com".formatted(appId)))
                    .build();

            try (KubernetesClient client = new KubernetesClientBuilder().withConfig(fromKubeconfig(K8S.getKubeConfigYaml()))
                    .build()) {
                client.resource(service).inNamespace("default").create();
                client.resource(deployment(deploymentId, true)).inNamespace("default").create();
                client.resource(configMap).inNamespace("default").create();
                log.info("Created k8s resources");
            }

            // Without the skip the gateway would query the (unreachable) OPA with the "0 == 1" deny sentinel
            // and fail; a 2xx proves OPA was skipped for the migrated application.
            await()
                    .atMost(30, TimeUnit.SECONDS)
                    .pollInterval(1, TimeUnit.SECONDS)
                    .untilAsserted(() -> {
                        webTestClient
                                .mutateWith(mockOidcLogin())
                                .get()
                                .uri("https://{appId}.userapps.contentgrid.com/test", appId)
                                .header("Host", "%s.userapps.contentgrid.com".formatted(appId))
                                .exchange()
                                .expectStatus().is2xxSuccessful()
                                .expectBody(String.class)
                                .value(body -> assertThat(body).isEqualTo("Hello ContentGrid!"));
                    });
        }
    }

    @Nested
    @Import(KindClientConfiguration.class)
    @SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
            "contentgrid.gateway.runtime-platform.enabled=true",
            "spring.main.cloud-platform=kubernetes",
            "servicediscovery.namespace=readinesstest",
            "servicediscovery.enabled=true"
    })
    class ReadinessTest {

        @Autowired
        ServiceCatalog serviceCatalog;

        @Test
        void serviceIsOnlyOfferedWhileItHasAReadyEndpoint() {
            var namespace = "readinesstest";
            var appId = ApplicationId.random();
            var deploymentId = DeploymentId.random();

            Service service = new ServiceBuilder()
                    .withNewMetadata()
                    .withName("integration-test-readiness-service")
                    .withLabels(Map.of(
                            "app.kubernetes.io/managed-by", "contentgrid",
                            "app.contentgrid.com/service-type", "api",
                            "app.contentgrid.com/application-id", appId.toString(),
                            "app.contentgrid.com/deployment-id", deploymentId.toString()
                    ))
                    .endMetadata()
                    .withNewSpec()
                    .withPorts(new ServicePortBuilder().withPort(NGINX.getFirstMappedPort()).withName("http").build())
                    // matches no pods, so the EndpointSlice controller adds a slice with "endpoints": null
                    .withSelector(Map.of("app.contentgrid.com/deployment-id", deploymentId.toString()))
                    .endSpec()
                    .build();

            try (KubernetesClient client = new KubernetesClientBuilder().withConfig(fromKubeconfig(K8S.getKubeConfigYaml()))
                    .build()) {
                client.resource(new NamespaceBuilder().withNewMetadata().withName(namespace).endMetadata().build()).create();
                client.resource(service).inNamespace(namespace).create();
                await("Controller created an empty EndpointSlice")
                        .atMost(30, TimeUnit.SECONDS)
                        .until(() -> !client.discovery().v1().endpointSlices().inNamespace(namespace)
                                .withLabel("kubernetes.io/service-name", service.getMetadata().getName())
                                .withLabel("endpointslice.kubernetes.io/managed-by", "endpointslice-controller.k8s.io")
                                .list().getItems().isEmpty());
                client.resource(deployment(deploymentId, false)).inNamespace(namespace).create();
                await("Pod is running but not ready")
                        .atMost(2, TimeUnit.MINUTES)
                        .until(() -> client.pods().inNamespace(namespace)
                                .withLabel("app.contentgrid.com/deployment-id", deploymentId.toString())
                                .list().getItems().stream()
                                .anyMatch(pod -> pod.getStatus().getContainerStatuses().stream()
                                        .anyMatch(status -> status.getState().getRunning() != null)));

                await("No ready service found")
                        .during(Duration.ofSeconds(3))
                        .atMost(Duration.ofSeconds(5))
                        .until(() -> serviceCatalog.findByApplicationId(appId).isEmpty());

                setReady(client, namespace, deploymentId, true);
                await("Service is found once an endpoint is ready")
                        .atMost(30, TimeUnit.SECONDS)
                        .untilAsserted(() -> assertThat(serviceCatalog.findByApplicationId(appId)).hasSize(1));

                setReady(client, namespace, deploymentId, false);
                await("No ready service found after endpoint became not-ready")
                        .atMost(30, TimeUnit.SECONDS)
                        .untilAsserted(() -> assertThat(serviceCatalog.findByApplicationId(appId)).isEmpty());

                setReady(client, namespace, deploymentId, true);
                await("Service is found again")
                        .atMost(30, TimeUnit.SECONDS)
                        .untilAsserted(() -> assertThat(serviceCatalog.findByApplicationId(appId)).hasSize(1));

                client.resource(service).inNamespace(namespace).delete();
                await("No ready service found after deleting the service")
                        .atMost(30, TimeUnit.SECONDS)
                        .untilAsserted(() -> assertThat(serviceCatalog.findByApplicationId(appId)).isEmpty());
            }
        }
    }

    @Nested
    @Import(KindClientConfiguration.class)
    @SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
            "contentgrid.gateway.runtime-platform.enabled=true",
            "spring.main.cloud-platform=kubernetes",
            "servicediscovery.namespace=lifecycletest",
            "servicediscovery.enabled=true"
    })
    class ServiceLifecycleTest {

        private static final String NAMESPACE = "lifecycletest";

        @MockitoSpyBean
        ServiceCatalog serviceCatalog;

        @Test
        void updatedServiceIsNotDeleted() {
            var appId = ApplicationId.random();
            var deploymentId = DeploymentId.random();
            var service = apiService("integration-test-updated-service", appId, deploymentId);

            try (KubernetesClient client = new KubernetesClientBuilder().withConfig(fromKubeconfig(K8S.getKubeConfigYaml()))
                    .build()) {
                createNamespace(client);
                var uid = client.resource(service).inNamespace(NAMESPACE).create().getMetadata().getUid();
                client.resource(deployment(deploymentId, true)).inNamespace(NAMESPACE).create();
                await("Found ready endpoint")
                        .atMost(2, TimeUnit.MINUTES)
                        .untilAsserted(() -> assertThat(serviceCatalog.findByApplicationId(appId)).hasSize(1));

                // a label change keeps the UID but bumps the resourceVersion
                client.services().inNamespace(NAMESPACE).withName(service.getMetadata().getName())
                        .edit(current -> new ServiceBuilder(current)
                                .editMetadata().addToLabels("test.contentgrid.com/updated", "true").endMetadata()
                                .build());

                verify(serviceCatalog, timeout(30_000).times(2)).handleServiceAdded(argThat(hasInstanceId(uid)));

                // an EndpointSlice change leaves the Service's resourceVersion as is, so it must not add it again
                client.discovery().v1().endpointSlices().inNamespace(NAMESPACE)
                        .withLabel("kubernetes.io/service-name", service.getMetadata().getName())
                        .list().getItems()
                        .forEach(slice -> client.resource(slice).inNamespace(NAMESPACE)
                                .edit(current -> new EndpointSliceBuilder(current)
                                        .editMetadata().addToAnnotations("test.contentgrid.com/touched", "true").endMetadata()
                                        .build()));

                verify(serviceCatalog, after(3_000).times(2)).handleServiceAdded(argThat(hasInstanceId(uid)));
                verify(serviceCatalog, never()).handleServiceDeleted(argThat(hasInstanceId(uid)));
            }
        }

        @Test
        void recreatedServiceReplacesThePreviousInstance() {
            var appId = ApplicationId.random();
            var deploymentId = DeploymentId.random();
            var service = apiService("integration-test-recreated-service", appId, deploymentId);

            try (KubernetesClient client = new KubernetesClientBuilder().withConfig(fromKubeconfig(K8S.getKubeConfigYaml()))
                    .build()) {
                createNamespace(client);
                var originalUid = client.resource(service).inNamespace(NAMESPACE).create().getMetadata().getUid();
                client.resource(deployment(deploymentId, true)).inNamespace(NAMESPACE).create();
                await("Found ready endpoint")
                        .atMost(2, TimeUnit.MINUTES)
                        .untilAsserted(() -> assertThat(serviceCatalog.findByApplicationId(appId))
                                .extracting(ServiceInstance::getInstanceId).containsExactly(originalUid));
                verify(serviceCatalog, times(1)).handleServiceAdded(argThat(hasInstanceId(originalUid)));
                verify(serviceCatalog, never()).handleServiceDeleted(argThat(hasInstanceId(originalUid)));

                var serviceResource = client.services().inNamespace(NAMESPACE).withName(service.getMetadata().getName());
                serviceResource.delete();
                serviceResource.waitUntilCondition(Objects::isNull, 30, TimeUnit.SECONDS);
                // waiting for the delete before recreating makes every later handler call come after it
                verify(serviceCatalog, timeout(30_000).times(1)).handleServiceDeleted(argThat(hasInstanceId(originalUid)));

                var recreatedUid = client.resource(service).inNamespace(NAMESPACE).create().getMetadata().getUid();
                await("Only the new service is found")
                        .atMost(30, TimeUnit.SECONDS)
                        .untilAsserted(() -> assertThat(serviceCatalog.findByApplicationId(appId))
                                .extracting(ServiceInstance::getInstanceId).containsExactly(recreatedUid));
                verify(serviceCatalog, times(1)).handleServiceAdded(argThat(hasInstanceId(recreatedUid)));
                verify(serviceCatalog, never()).handleServiceDeleted(argThat(hasInstanceId(recreatedUid)));

                serviceResource.delete();
                await("No more services found")
                        .atMost(30, TimeUnit.SECONDS)
                        .untilAsserted(() -> assertThat(serviceCatalog.findByApplicationId(appId)).isEmpty());
                verify(serviceCatalog, times(1)).handleServiceDeleted(argThat(hasInstanceId(recreatedUid)));
                verify(serviceCatalog, times(1)).handleServiceAdded(argThat(hasInstanceId(originalUid)));
                verify(serviceCatalog, times(1)).handleServiceDeleted(argThat(hasInstanceId(originalUid)));
                verify(serviceCatalog, times(1)).handleServiceAdded(argThat(hasInstanceId(recreatedUid)));
                verify(serviceCatalog, times(1)).handleServiceDeleted(argThat(hasInstanceId(recreatedUid)));
            }
        }

        private static void createNamespace(KubernetesClient client) {
            client.resource(new NamespaceBuilder().withNewMetadata().withName(NAMESPACE).endMetadata().build())
                    .serverSideApply();
        }

        private static ArgumentMatcher<ServiceInstance> hasInstanceId(String instanceId) {
            return instance -> instanceId.equals(instance.getInstanceId());
        }

        private static Service apiService(String name, ApplicationId appId, DeploymentId deploymentId) {
            return new ServiceBuilder()
                    .withNewMetadata()
                    .withName(name)
                    .withLabels(Map.of(
                            "app.kubernetes.io/managed-by", "contentgrid",
                            "app.contentgrid.com/service-type", "api",
                            "app.contentgrid.com/application-id", appId.toString(),
                            "app.contentgrid.com/deployment-id", deploymentId.toString()
                    ))
                    .endMetadata()
                    .withNewSpec()
                    .withPorts(new ServicePortBuilder().withPort(NGINX.getFirstMappedPort()).withName("http").build())
                    .withSelector(Map.of("app.contentgrid.com/deployment-id", deploymentId.toString()))
                    .endSpec()
                    .build();
        }
    }

    private static final String READY_FILE = "/tmp/ready";

    private static Deployment deployment(DeploymentId deploymentId, boolean ready) {
        var labels = Map.of("app.contentgrid.com/deployment-id", deploymentId.toString());
        var startup = ready ? "touch %s; exec sleep 3600".formatted(READY_FILE) : "exec sleep 3600";
        return new DeploymentBuilder()
                .withNewMetadata()
                .withName("integration-test-" + deploymentId)
                .endMetadata()
                .withNewSpec()
                .withReplicas(1)
                .withNewSelector().withMatchLabels(labels).endSelector()
                .withNewTemplate()
                .withNewMetadata().withLabels(labels).endMetadata()
                .withNewSpec()
                .withTerminationGracePeriodSeconds(0L)
                .addNewContainer()
                .withName("app")
                .withImage("docker.io/library/busybox:1.36")
                .withCommand("sh", "-c", startup)
                .withNewReadinessProbe()
                    .withNewExec().withCommand("cat", READY_FILE).endExec()
                    .withPeriodSeconds(1)
                    .withFailureThreshold(1)
                .endReadinessProbe()
                .endContainer()
                .endSpec()
                .endTemplate()
                .endSpec()
                .build();
    }

    private static void setReady(KubernetesClient client, String namespace, DeploymentId deploymentId, boolean ready) {
        var pod = client.pods().inNamespace(namespace)
                .withLabel("app.contentgrid.com/deployment-id", deploymentId.toString())
                .list().getItems().getFirst();
        var command = ready ? "touch " + READY_FILE : "rm " + READY_FILE;
        var stderr = new ByteArrayOutputStream();
        try (var exec = client.pods().inNamespace(namespace).withName(pod.getMetadata().getName())
                .inContainer("app")
                .writingError(stderr)
                .exec("sh", "-c", command)) {
            assertThat(exec.exitCode().join()).as(stderr::toString).isZero();
        }
    }
}
