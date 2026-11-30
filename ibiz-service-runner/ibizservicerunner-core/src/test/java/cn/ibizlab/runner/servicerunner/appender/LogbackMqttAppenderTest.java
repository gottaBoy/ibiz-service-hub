package cn.ibizlab.runner.servicerunner.appender;

import ch.qos.logback.core.ContextBase;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.core.encoder.EncoderBase;
import ch.qos.logback.core.status.Status;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.ibizsys.runtime.ISystemRuntime;
import net.ibizsys.runtime.util.SystemRuntimeHolder;
import org.eclipse.paho.client.mqttv3.MqttAsyncClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.MqttToken;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.logging.LoggingInitializationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class LogbackMqttAppenderTest {
    private final List<TestAppender> appenders = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        SystemRuntimeHolder.clear();
        appenders.forEach(TestAppender::stop);
    }

    @Test
    void connectsAnonymouslyWithNativeReconnectAndBoundedWaits() throws Exception {
        TestAppender appender = appender();
        appender.start();
        appender.start();

        assertTrue(appender.isStarted());
        assertEquals(1, appender.creations);
        assertEquals("ws://configured-broker:8083/mqtt", appender.createdBroker);
        assertEquals("runner-one", appender.createdClientId);
        assertTrue(appender.client.options.isCleanSession());
        assertTrue(appender.client.options.isAutomaticReconnect());
        assertEquals(5, appender.client.options.getConnectionTimeout());
        assertNull(appender.client.options.getUserName());
        assertNull(appender.client.options.getPassword());
        assertNull(appender.client.options.getServerURIs());
        assertEquals(Arrays.asList(5000L), appender.client.connectToken.waits);
    }

    @Test
    void passesCredentialsExactlyWithoutTrimmingOrEncoding() throws Exception {
        TestAppender appender = appender();
        String username = " user-\u4e2d ";
        String password = " \u5bc6\u7801\uD83D\uDE80e\u0301\"\\\n ";
        appender.setUsername(username);
        appender.setPassword(password);
        appender.start();

        assertTrue(appender.isStarted());
        assertEquals(username, appender.client.options.getUserName());
        assertArrayEquals(password.toCharArray(), appender.client.options.getPassword());
    }

    @Test
    void supportsEmptyOptionalCredentialsAndUsernameWithoutPassword() throws Exception {
        TestAppender anonymous = appender();
        anonymous.setUsername("");
        anonymous.setPassword("");
        anonymous.start();
        assertNull(anonymous.client.options.getUserName());
        assertNull(anonymous.client.options.getPassword());

        TestAppender usernameOnly = appender();
        usernameOnly.setUsername("publisher");
        usernameOnly.setPassword("");
        usernameOnly.start();
        assertEquals("publisher", usernameOnly.client.options.getUserName());
        assertNull(usernameOnly.client.options.getPassword());
    }

    @Test
    void springLogbackXmlBindsExternalCredentialsWithoutAddingThemToContext() throws Exception {
        for (boolean authenticated : Arrays.asList(false, true)) {
            Map<String, Object> properties = new HashMap<>();
            properties.put("logging.mqtt.brokerUrl", "ws://configured-broker:8083/mqtt");
            properties.put("logging.mqtt.clientId", "xml-runner");
            properties.put("logging.mqtt.topic", "xml-topic");
            if (authenticated) {
                properties.put("logging.mqtt.username", "private-user");
                properties.put("logging.mqtt.password", "private-password");
            }
            StandardEnvironment environment = new StandardEnvironment();
            environment.getPropertySources().addFirst(new MapPropertySource("mqtt-test", properties));
            Constructor<?> constructor = Class.forName(
                    "org.springframework.boot.logging.logback.SpringBootJoranConfigurator")
                    .getDeclaredConstructor(LoggingInitializationContext.class);
            constructor.setAccessible(true);
            JoranConfigurator configurator = (JoranConfigurator) constructor.newInstance(
                    new LoggingInitializationContext(environment));
            LoggerContext context = new LoggerContext();
            configurator.setContext(context);
            XmlAppender.configured = null;
            try {
                configurator.doConfigure(new ByteArrayInputStream(mqttConfiguration()));
                XmlAppender appender = XmlAppender.configured;
                assertTrue(appender != null && appender.isStarted(), statusesText(context));
                assertNull(context.getProperty("LOG_MQTT_USERNAME"));
                assertNull(context.getProperty("LOG_MQTT_PASSWORD"));
                assertEquals(authenticated ? "private-user" : null, appender.client.options.getUserName());
                assertArrayEquals(authenticated ? "private-password".toCharArray() : null,
                        appender.client.options.getPassword());
                LoggingEvent event = new LoggingEvent();
                event.setMessage("xml-content");
                event.setLoggerName("mqtt-test");
                event.setLevel(ch.qos.logback.classic.Level.INFO);
                appender.doAppend(event);
                assertEquals(Arrays.asList("xml-topic"), appender.client.topics);
                assertEquals("xml-runner", new ObjectMapper()
                        .readTree(appender.client.messages.get(0).getPayload()).get("subtype").asText());
                assertFalse(statusesText(context).contains("private-password"));
            } finally {
                if (XmlAppender.configured != null) {
                    XmlAppender.configured.stop();
                }
                context.stop();
            }
        }
    }

    @Test
    void rejectsMissingConfigurationAndWildcardDefaultTopicsBeforeCreatingClient() throws Exception {
        List<Consumer<TestAppender>> invalid = Arrays.asList(
                appender -> appender.setEncoder(null),
                appender -> appender.setBrokerUrl(" "),
                appender -> appender.setClientId(null),
                appender -> appender.setTopic(""),
                appender -> appender.setTopic("other/#"),
                appender -> appender.setTopic("other/+"),
                appender -> appender.setPassword("private-password"),
                appender -> {
                    appender.setUsername(" ");
                    appender.setPassword("private-password");
                });
        for (Consumer<TestAppender> configure : invalid) {
            TestAppender appender = appender();
            configure.accept(appender);
            appender.start();
            appender.stop();
            assertFalse(appender.isStarted());
            assertEquals(0, appender.creations);
            assertSanitized(appender);
        }
    }

    @Test
    void sanitizesActualPahoUriValidationErrors() {
        LogbackMqttAppender appender = new LogbackMqttAppender();
        appender.setContext(new ContextBase());
        appender.setEncoder(new TextEncoder());
        appender.setBrokerUrl("invalid://private-user:private-password@broker");
        appender.setClientId("runner-one");
        appender.setTopic("configured-topic");

        appender.start();
        appender.stop();

        assertFalse(appender.isStarted());
        assertSanitized(appender);
    }

    @Test
    void closesAfterConnectFailureAndCanStartWithANewClient() throws Exception {
        TestAppender appender = appender();
        StubClient failed = appender.client;
        failed.connectFailure = secretException();
        appender.start();

        assertFalse(appender.isStarted());
        assertEquals(1, failed.forcedDisconnects);
        assertEquals(1, failed.closes);
        appender.stop();
        assertEquals(1, failed.closes);
        assertSanitized(appender);

        appender.client = new StubClient();
        appender.start();
        assertTrue(appender.isStarted());
        assertEquals(2, appender.creations);
    }

    @Test
    void abortsTimedOutConnectAndStillClosesWhenForcedDisconnectFails() throws Exception {
        TestAppender appender = appender();
        appender.client.connectToken.failure = new MqttException(MqttException.REASON_CODE_CLIENT_TIMEOUT);
        appender.client.forcedDisconnectFailure = secretException();
        appender.start();

        assertFalse(appender.isStarted());
        assertEquals(Arrays.asList(5000L), appender.client.connectToken.waits);
        assertEquals(1, appender.client.forcedDisconnects);
        assertEquals(1, appender.client.closes);
        assertSanitized(appender);
    }

    @Test
    void publishesExactConsoleEnvelopeAndUtf8ContentOnDefaultTopic() throws Exception {
        TestAppender appender = appender();
        appender.start();
        String content = "\u4e2d\u6587\uD83D\uDE80e\u0301\"\\\nnext";
        appender.doAppend(content);

        assertEquals(Arrays.asList("configured-topic"), appender.client.topics);
        JsonNode expected = new ObjectMapper().createObjectNode()
                .put("type", "CONSOLE").put("subtype", "runner-one").put("content", content);
        byte[] payload = appender.client.messages.get(0).getPayload();
        assertArrayEquals(new ObjectMapper().writeValueAsBytes(expected), payload);
        assertEquals(expected, new ObjectMapper().readTree(payload));
        assertEquals(1, appender.client.messages.get(0).getQos());
        assertFalse(appender.client.messages.get(0).isRetained());
        assertEquals(Arrays.asList(5000L), appender.client.publishToken.waits);
    }

    @Test
    void resolvesTopicFromCurrentRuntimeForEachEventAndFallsBackForEmptyId() throws Exception {
        TestAppender appender = appender();
        appender.start();
        SystemRuntimeHolder.push(runtime("system-one"));
        appender.doAppend("one");
        SystemRuntimeHolder.poll();
        SystemRuntimeHolder.push(runtime("system-two"));
        appender.doAppend("two");
        SystemRuntimeHolder.poll();
        SystemRuntimeHolder.push(runtime(""));
        appender.doAppend("empty");
        SystemRuntimeHolder.poll();
        SystemRuntimeHolder.push(runtime(null));
        appender.doAppend("null");
        SystemRuntimeHolder.poll();
        appender.doAppend("none");

        assertEquals(Arrays.asList("system-one", "system-two", "configured-topic",
                "configured-topic", "configured-topic"), appender.client.topics);
    }

    @Test
    void dropsOfflineEventsWithoutEncodingOrReconnectLoopsAndResumesAfterReconnect() throws Exception {
        TestAppender appender = appender();
        appender.start();
        appender.client.connected = false;
        int statusCount = statuses(appender).size();
        for (int i = 0; i < 100; i++) {
            appender.doAppend("offline");
        }
        assertEquals(0, appender.encoder.encodes);
        assertTrue(appender.client.messages.isEmpty());
        assertTrue(appender.isStarted());
        assertTrue(appender.client.options.isAutomaticReconnect());
        assertEquals(1, appender.client.connects);
        assertEquals(statusCount + 1, statuses(appender).size());

        appender.client.connected = true;
        appender.doAppend("reconnected");
        appender.client.connected = false;
        appender.doAppend("next outage");
        assertEquals(1, appender.encoder.encodes);
        assertEquals(1, appender.client.messages.size());
        assertEquals(statusCount + 2, statuses(appender).size());
    }

    @Test
    void handlesConnectionLostBetweenCheckAndPublishWithoutLeakingOrDisablingRecovery() throws Exception {
        TestAppender appender = appender();
        appender.start();
        appender.client.publishFailure = secretException();
        appender.doAppend("first failure");
        appender.doAppend("repeated failure");
        assertEquals(1, statuses(appender).size());
        assertTrue(appender.isStarted());
        assertEquals(1, appender.client.connects);
        assertSanitized(appender);

        appender.client.publishFailure = null;
        appender.doAppend("recovered");
        assertEquals(1, appender.client.messages.size());
        appender.client.publishFailure = secretException();
        appender.doAppend("new failure");
        assertEquals(2, statuses(appender).size());
    }

    @Test
    void handlesPublishTimeoutAndEncoderFailureWithoutLoggingEventOrExceptionContent() throws Exception {
        TestAppender appender = appender();
        appender.start();
        appender.client.publishToken.failure = secretException();
        appender.doAppend("private-password");
        assertEquals(Arrays.asList(5000L), appender.client.publishToken.waits);
        assertSanitized(appender);

        appender.client.publishToken.failure = null;
        appender.doAppend("recovered");
        appender.encoder.failure = new IllegalArgumentException("private-password");
        appender.doAppend("private-password");
        assertSanitized(appender);
    }

    @Test
    void boundsGracefulStopAndClosesExactlyOnce() throws Exception {
        TestAppender appender = appender();
        appender.start();
        appender.stop();
        appender.stop();

        assertFalse(appender.isStarted());
        assertEquals(1, appender.client.disconnects);
        assertEquals(1000L, appender.client.quiesceTimeout);
        assertEquals(Arrays.asList(1000L), appender.client.disconnectToken.waits);
        assertEquals(1, appender.client.forcedDisconnects);
        assertEquals(0L, appender.client.forceQuiesceTimeout);
        assertEquals(1000L, appender.client.forceDisconnectTimeout);
        assertFalse(appender.client.forceSendDisconnect);
        assertTrue(appender.client.forceClose);
        assertEquals(1, appender.client.closes);
    }

    @Test
    void closesWhenGracefulDisconnectThrowsOrTimesOut() throws Exception {
        for (boolean timeout : Arrays.asList(false, true)) {
            TestAppender appender = appender();
            appender.start();
            if (timeout) {
                appender.client.disconnectToken.failure = secretException();
            } else {
                appender.client.disconnectFailure = secretException();
            }
            appender.stop();
            assertFalse(appender.isStarted());
            assertEquals(1, appender.client.forcedDisconnects);
            assertEquals(1, appender.client.closes);
            assertSanitized(appender);
        }
    }

    @Test
    void stopsDuringOfflineRecoveryAndSanitizesCleanupFailures() throws Exception {
        TestAppender appender = appender();
        appender.start();
        appender.client.connected = false;
        appender.client.forcedDisconnectFailure = secretException();
        appender.client.closeFailure = secretException();
        appender.stop();
        assertFalse(appender.isStarted());
        assertEquals(0, appender.client.disconnects);
        assertEquals(1, appender.client.forcedDisconnects);
        assertEquals(1, appender.client.closes);
        assertSanitized(appender);
    }

    private TestAppender appender() throws MqttException {
        TestAppender appender = new TestAppender();
        appender.setContext(new ContextBase());
        appender.setBrokerUrl("ws://configured-broker:8083/mqtt");
        appender.setClientId("runner-one");
        appender.setTopic("configured-topic");
        appender.setEncoder(appender.encoder);
        appenders.add(appender);
        return appender;
    }

    private static ISystemRuntime runtime(String systemId) {
        return (ISystemRuntime) Proxy.newProxyInstance(ISystemRuntime.class.getClassLoader(),
                new Class<?>[]{ISystemRuntime.class}, (proxy, method, arguments) -> {
                    if ("getPSDevSlnSysId".equals(method.getName())) {
                        return systemId;
                    }
                    throw new AssertionError("Unexpected runtime call: " + method.getName());
                });
    }

    private static MqttException secretException() {
        return new MqttException(new IllegalStateException("private-user private-password"));
    }

    private static byte[] mqttConfiguration() throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        Document original = factory.newDocumentBuilder().parse(Paths.get(System.getProperty(
                "mqtt.appender.config", "../ibizservicerunner-provider/src/main/resources/logback-mqtt.xml"))
                .toFile());
        Document selected = factory.newDocumentBuilder().newDocument();
        Element configuration = selected.createElement("configuration");
        selected.appendChild(configuration);
        // Load the real MQTT configuration without starting its file and console appenders.
        for (Node node = original.getDocumentElement().getFirstChild(); node != null; node = node.getNextSibling()) {
            if (!(node instanceof Element)) {
                continue;
            }
            Element element = (Element) node;
            String name = element.getAttribute("name");
            if (("springProperty".equals(element.getTagName())
                    && (name.startsWith("LOG_MQTT_") || name.equals("LOG_STOP_WORDS")))
                    || ("property".equals(element.getTagName()) && name.equals("LOG_PATTERN_MQTT"))
                    || ("appender".equals(element.getTagName()) && name.equals("MQTT"))) {
                Element copied = (Element) selected.importNode(node, true);
                if ("appender".equals(element.getTagName())) {
                    copied.setAttribute("class", XmlAppender.class.getName());
                }
                configuration.appendChild(copied);
            }
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        TransformerFactory.newInstance().newTransformer().transform(new DOMSource(selected), new StreamResult(bytes));
        return bytes.toByteArray();
    }

    private static String statusesText(LoggerContext context) {
        return context.getStatusManager().getCopyOfStatusList().toString();
    }

    private static List<Status> statuses(LogbackMqttAppender appender) {
        return appender.getContext().getStatusManager().getCopyOfStatusList();
    }

    private static void assertSanitized(LogbackMqttAppender appender) {
        assertFalse(statuses(appender).isEmpty());
        for (Status status : statuses(appender)) {
            assertFalse(status.getMessage().contains("private-user"));
            assertFalse(status.getMessage().contains("private-password"));
            assertNull(status.getThrowable());
        }
    }

    private static class TestAppender extends LogbackMqttAppender {
        private final TextEncoder encoder = new TextEncoder();
        private StubClient client = new StubClient();
        private int creations;
        private String createdBroker;
        private String createdClientId;

        private TestAppender() throws MqttException {
        }

        @Override
        protected MqttAsyncClient createMqttClient(String brokerUrl, String clientId) {
            creations++;
            createdBroker = brokerUrl;
            createdClientId = clientId;
            return client;
        }
    }

    public static class XmlAppender extends LogbackMqttAppender {
        private static XmlAppender configured;
        private final StubClient client;

        public XmlAppender() throws MqttException {
            client = new StubClient();
            configured = this;
        }

        @Override
        protected MqttAsyncClient createMqttClient(String brokerUrl, String clientId) {
            return client;
        }
    }

    private static class TextEncoder extends EncoderBase<Object> {
        private int encodes;
        private RuntimeException failure;

        @Override
        public byte[] headerBytes() {
            return null;
        }

        @Override
        public byte[] encode(Object event) {
            encodes++;
            if (failure != null) {
                throw failure;
            }
            return event.toString().getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public byte[] footerBytes() {
            return null;
        }
    }

    private static class StubToken extends MqttToken {
        private final List<Long> waits = new ArrayList<>();
        private MqttException failure;
        private final Runnable completed;

        private StubToken(Runnable completed) {
            this.completed = completed;
        }

        @Override
        public void waitForCompletion() {
            throw new AssertionError("Unbounded token wait");
        }

        @Override
        public void waitForCompletion(long timeout) throws MqttException {
            assertTrue(timeout > 0);
            waits.add(timeout);
            if (failure != null) {
                throw failure;
            }
            completed.run();
        }
    }

    private static class StubDeliveryToken extends MqttDeliveryToken {
        private final List<Long> waits = new ArrayList<>();
        private MqttException failure;

        @Override
        public void waitForCompletion() {
            throw new AssertionError("Unbounded delivery wait");
        }

        @Override
        public void waitForCompletion(long timeout) throws MqttException {
            assertTrue(timeout > 0);
            waits.add(timeout);
            if (failure != null) {
                throw failure;
            }
        }
    }

    private static class StubClient extends MqttAsyncClient {
        private boolean connected;
        private final StubToken connectToken = new StubToken(() -> connected = true);
        private final StubToken disconnectToken = new StubToken(() -> connected = false);
        private final StubDeliveryToken publishToken = new StubDeliveryToken();
        private final List<String> topics = new ArrayList<>();
        private final List<MqttMessage> messages = new ArrayList<>();
        private MqttConnectOptions options;
        private MqttException connectFailure;
        private MqttException publishFailure;
        private MqttException disconnectFailure;
        private MqttException forcedDisconnectFailure;
        private MqttException closeFailure;
        private int connects;
        private int disconnects;
        private int forcedDisconnects;
        private int closes;
        private long quiesceTimeout;
        private long forceQuiesceTimeout;
        private long forceDisconnectTimeout;
        private boolean forceSendDisconnect;
        private boolean forceClose;

        private StubClient() throws MqttException {
            super("tcp://unused.invalid:1883", "stub-client", new MemoryPersistence());
        }

        @Override
        public MqttToken connect(MqttConnectOptions options) throws MqttException {
            connects++;
            this.options = options;
            if (connectFailure != null) {
                throw connectFailure;
            }
            return connectToken;
        }

        @Override
        public boolean isConnected() {
            return connected;
        }

        @Override
        public MqttDeliveryToken publish(String topic, MqttMessage message) throws MqttException {
            if (publishFailure != null) {
                throw publishFailure;
            }
            topics.add(topic);
            messages.add(message);
            return publishToken;
        }

        @Override
        public MqttToken disconnect(long quiesceTimeout) throws MqttException {
            disconnects++;
            this.quiesceTimeout = quiesceTimeout;
            if (disconnectFailure != null) {
                throw disconnectFailure;
            }
            return disconnectToken;
        }

        @Override
        public void disconnectForcibly(long quiesceTimeout, long disconnectTimeout, boolean sendDisconnect)
                throws MqttException {
            forcedDisconnects++;
            forceQuiesceTimeout = quiesceTimeout;
            forceDisconnectTimeout = disconnectTimeout;
            forceSendDisconnect = sendDisconnect;
            if (forcedDisconnectFailure != null) {
                throw forcedDisconnectFailure;
            }
            connected = false;
        }

        @Override
        public void close(boolean force) throws MqttException {
            closes++;
            forceClose = force;
            super.close(force);
            if (closeFailure != null) {
                throw closeFailure;
            }
        }
    }
}
