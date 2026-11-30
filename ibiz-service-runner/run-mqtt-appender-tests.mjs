#!/usr/bin/env node
import { mkdtempSync, mkdirSync, rmSync, writeFileSync, existsSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { spawnSync } from 'node:child_process';

// Compile only the production appender and focused tests against cached dependencies.
const runner = dirname(fileURLToPath(import.meta.url));
const workspace = resolve(runner, '../..');
const cache = process.env.MAVEN_REPO_LOCAL ?? join(process.env.HOME, '.m2/repository');
const jdk = process.env.MQTT_TEST_JAVA_HOME
  ?? join(workspace, '.artifacts/local-java-toolchain-20261122-r1/openjdk');
const artifacts = [
  'org/eclipse/paho/org.eclipse.paho.client.mqttv3/1.2.5/org.eclipse.paho.client.mqttv3-1.2.5.jar',
  'ch/qos/logback/logback-core/1.2.3/logback-core-1.2.3.jar',
  'ch/qos/logback/logback-classic/1.2.3/logback-classic-1.2.3.jar',
  'org/slf4j/slf4j-api/1.7.30/slf4j-api-1.7.30.jar',
  'com/fasterxml/jackson/core/jackson-core/2.11.3/jackson-core-2.11.3.jar',
  'com/fasterxml/jackson/core/jackson-databind/2.11.3/jackson-databind-2.11.3.jar',
  'com/fasterxml/jackson/core/jackson-annotations/2.11.3/jackson-annotations-2.11.3.jar',
  'org/springframework/spring-core/5.3.1/spring-core-5.3.1.jar',
  'org/springframework/spring-jcl/5.3.1/spring-jcl-5.3.1.jar',
  'org/springframework/boot/spring-boot/2.4.0/spring-boot-2.4.0.jar',
  'cn/ibizlab/plugin/ibiz-runtime/8.1.0.584.1/ibiz-runtime-8.1.0.584.1.jar',
  'cn/ibizlab/plugin/ibiz-model/8.1.0.584.1/ibiz-model-8.1.0.584.1.jar',
  'org/codehaus/groovy/groovy/3.0.20/groovy-3.0.20.jar',
  'org/codehaus/groovy/groovy-templates/3.0.20/groovy-templates-3.0.20.jar',
  'org/junit/jupiter/junit-jupiter-api/5.7.0/junit-jupiter-api-5.7.0.jar',
  'org/junit/jupiter/junit-jupiter-engine/5.7.0/junit-jupiter-engine-5.7.0.jar',
  'org/junit/platform/junit-platform-commons/1.7.0/junit-platform-commons-1.7.0.jar',
  'org/junit/platform/junit-platform-engine/1.7.0/junit-platform-engine-1.7.0.jar',
  'org/junit/platform/junit-platform-launcher/1.7.0/junit-platform-launcher-1.7.0.jar',
  'org/apiguardian/apiguardian-api/1.1.0/apiguardian-api-1.1.0.jar',
  'org/opentest4j/opentest4j/1.2.0/opentest4j-1.2.0.jar',
].map(path => join(cache, path));
for (const path of [...artifacts, join(jdk, 'bin/javac'), join(jdk, 'bin/java')]) {
  if (!existsSync(path)) throw new Error(`Required cached input missing: ${path}`);
}
const target = join(runner, 'mqtt-appender-test-target');
mkdirSync(target, { recursive: true });
const output = mkdtempSync(join(target, 'mqtt-appender-tests-'));
try {
  const launcher = join(output, 'MqttAppenderTestLauncher.java');
  writeFileSync(launcher, `
import java.io.PrintWriter;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;

public class MqttAppenderTestLauncher {
    public static void main(String[] args) {
        SummaryGeneratingListener listener = new SummaryGeneratingListener();
        LauncherFactory.create().execute(LauncherDiscoveryRequestBuilder.request()
                .selectors(DiscoverySelectors.selectClass(
                    "cn.ibizlab.runner.servicerunner.appender.LogbackMqttAppenderTest"))
                .build(), listener);
        listener.getSummary().printTo(new PrintWriter(System.out, true));
        listener.getSummary().printFailuresTo(new PrintWriter(System.out, true));
        if (listener.getSummary().getTestsFoundCount() == 0
                || listener.getSummary().getTotalFailureCount() > 0) {
            System.exit(1);
        }
    }
}
`);
  const classpath = artifacts.join(':');
  const appender = 'cn/ibizlab/runner/servicerunner/appender/LogbackMqttAppender';
  const core = join(runner, 'ibizservicerunner-core/src');
  run(join(jdk, 'bin/javac'), ['--release', '11', '-encoding', 'UTF-8', '-proc:none',
    '-cp', classpath, '-d', output,
    join(core, 'main/java', `${appender}.java`),
    join(core, 'main/java', 'cn/ibizlab/runner/servicerunner/appender/LogStopWordsFilter.java'),
    join(core, 'test/java', `${appender}Test.java`), launcher]);
  run(join(jdk, 'bin/java'), ['-Xmx192m', '-XX:ActiveProcessorCount=2',
    `-Dmqtt.appender.config=${join(runner, 'ibizservicerunner-provider/src/main/resources/logback-mqtt.xml')}`,
    '-cp', `${output}:${classpath}`, 'MqttAppenderTestLauncher']);
} finally {
  rmSync(output, { recursive: true, force: true });
}

function run(executable, args) {
  const result = spawnSync(executable, args, { cwd: runner, stdio: 'inherit', timeout: 60000 });
  if (result.error) throw result.error;
  if (result.status !== 0) throw new Error(`${executable} exited ${result.status}`);
}
