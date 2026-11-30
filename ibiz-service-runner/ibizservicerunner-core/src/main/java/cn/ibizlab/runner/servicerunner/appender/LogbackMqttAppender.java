package cn.ibizlab.runner.servicerunner.appender;

import ch.qos.logback.core.AppenderBase;
import ch.qos.logback.core.encoder.Encoder;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import net.ibizsys.runtime.ISystemRuntime;
import net.ibizsys.runtime.util.SystemRuntimeHolder;
import org.eclipse.paho.client.mqttv3.MqttAsyncClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.MqttTopic;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;

public class LogbackMqttAppender extends AppenderBase<Object> {
    private static final int CONNECTION_TIMEOUT_SECONDS = 5;
    private static final long OPERATION_TIMEOUT_MILLIS = 5000L;
    private static final long DISCONNECT_TIMEOUT_MILLIS = 1000L;
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private Encoder<Object> encoder;
    private String brokerUrl;
    private String topic;
    private String clientId;
    private String username;
    private String password;
    private MqttAsyncClient mqttClient;
    private boolean publishFailureReported;

    @Override
    public synchronized void start() {
        if (isStarted()) {
            return;
        }
        if (encoder == null || !StringUtils.hasText(brokerUrl)
                || !StringUtils.hasText(clientId) || !StringUtils.hasText(topic)) {
            addError("MQTT logging requires an encoder, brokerUrl, clientId and topic");
            return;
        }
        if (StringUtils.hasLength(password) && !StringUtils.hasText(username)) {
            addError("MQTT logging password requires a username");
            return;
        }
        try {
            MqttTopic.validate(topic, false);
            MqttConnectOptions options = new MqttConnectOptions();
            options.setCleanSession(true);
            options.setAutomaticReconnect(true);
            options.setConnectionTimeout(CONNECTION_TIMEOUT_SECONDS);
            if (StringUtils.hasText(username)) {
                options.setUserName(username);
                if (StringUtils.hasLength(password)) {
                    options.setPassword(password.toCharArray());
                }
            }
            mqttClient = createMqttClient(brokerUrl, clientId);
            mqttClient.connect(options).waitForCompletion(OPERATION_TIMEOUT_MILLIS);
            publishFailureReported = false;
            super.start();
        } catch (MqttException | RuntimeException e) {
            reportError("MQTT logging connection failed", e);
            closeMqttClient();
        }
    }

    protected MqttAsyncClient createMqttClient(String brokerUrl, String clientId) throws MqttException {
        return new MqttAsyncClient(brokerUrl, clientId, new MemoryPersistence());
    }

    @Override
    protected synchronized void append(Object eventObject) {
        try {
            // Drop offline logs instead of blocking application threads or buffering stale output.
            if (mqttClient == null || !mqttClient.isConnected()) {
                if (!publishFailureReported) {
                    addWarn("MQTT logging is offline; log messages are being dropped");
                    publishFailureReported = true;
                }
                return;
            }
            byte[] byteArray = encoder.encode(eventObject);
            String formattedMessage = new String(byteArray, StandardCharsets.UTF_8);
            ObjectNode jsonLog = OBJECT_MAPPER.createObjectNode();
            jsonLog.put("type", "CONSOLE");
            jsonLog.put("subtype", clientId);
            jsonLog.put("content", formattedMessage);
            MqttMessage mqttMessage = new MqttMessage(OBJECT_MAPPER.writeValueAsBytes(jsonLog));
            mqttClient.publish(getDynaTopic(), mqttMessage).waitForCompletion(OPERATION_TIMEOUT_MILLIS);
            publishFailureReported = false;
        } catch (MqttException | JsonProcessingException | RuntimeException e) {
            if (!publishFailureReported) {
                reportError("MQTT logging publish failed", e);
                publishFailureReported = true;
            }
        }
    }

    private String getDynaTopic() {
        ISystemRuntime iSystemRuntime =	SystemRuntimeHolder.peek();
        if(iSystemRuntime == null) {
            return topic;
        }

        String strPSDevSlnSysId = iSystemRuntime.getPSDevSlnSysId();
        if(!StringUtils.hasLength(strPSDevSlnSysId)) {
            return topic;
        }
        return strPSDevSlnSysId;
    }

    @Override
    public synchronized void stop() {
        super.stop();
        closeMqttClient();
    }

    private void closeMqttClient() {
        MqttAsyncClient client = mqttClient;
        mqttClient = null;
        if (client == null) {
            return;
        }
        try {
            if (client.isConnected()) {
                client.disconnect(DISCONNECT_TIMEOUT_MILLIS).waitForCompletion(DISCONNECT_TIMEOUT_MILLIS);
            }
        } catch (MqttException | RuntimeException e) {
            reportError("MQTT logging disconnect failed", e);
        } finally {
            // Also abort a timed-out connection or a reconnect that is in progress.
            try {
                client.disconnectForcibly(0L, DISCONNECT_TIMEOUT_MILLIS, false);
            } catch (MqttException | RuntimeException e) {
                reportError("MQTT logging forced disconnect failed", e);
            } finally {
                try {
                    client.close(true);
                } catch (MqttException | RuntimeException e) {
                    reportError("MQTT logging close failed", e);
                }
            }
        }
    }

    private void reportError(String message, Exception error) {
        // Broker URIs and exception messages may contain credentials; use Logback's status channel only.
        if (error instanceof MqttException) {
            addError(message + " (reason code " + ((MqttException) error).getReasonCode() + ")");
        } else {
            addError(message);
        }
    }

    public void setUsername(String username) {
        this.username = username;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public String getBrokerUrl() {
        return brokerUrl;
    }

    public void setBrokerUrl(String brokerUrl) {
        this.brokerUrl = brokerUrl;
    }

    public String getTopic() {
        return topic;
    }

    public void setTopic(String topic) {
        this.topic = topic;
    }

    public String getClientId() {
        return clientId;
    }

    public void setClientId(String clientId) {
        this.clientId = clientId;
    }

    // Getter 和 Setter 方法
    public Encoder<Object> getEncoder() {
        return encoder;
    }

    public void setEncoder(Encoder<Object> encoder) {
        this.encoder = encoder;
    }
}

