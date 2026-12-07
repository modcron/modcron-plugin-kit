// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Context;
import com.modcron.node.NodeInfo;
import com.modcron.node.Registration;
import com.modcron.node.ScheduleSource;
import com.modcron.node.TriggerHost;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * A stop that comes while start is still in {@code started} (the server shutting down just as a
 * crashed trigger starts again) still closes what {@code started} made, and no poll begins.
 */
class StopWhileStartingTest {
  record Config() {}

  /** A trigger whose start makes something, slowly. */
  static final class Slow extends PollingTrigger<Config> {
    final CountDownLatch inStarted = new CountDownLatch(1);
    final CountDownLatch letStart = new CountDownLatch(1);
    final AtomicBoolean made = new AtomicBoolean();
    final AtomicBoolean closed = new AtomicBoolean();
    final AtomicBoolean polled = new AtomicBoolean();

    @Override
    protected Duration interval(Config c) {
      return Duration.ofSeconds(60);
    }

    @Override
    protected String serviceName(Config c) {
      return "Slow";
    }

    @Override
    protected void started(TriggerHost<Config> host) throws Exception {
      inStarted.countDown();
      letStart.await(5, TimeUnit.SECONDS);
      made.set(true);
    }

    @Override
    protected void stopping(TriggerHost<Config> host) {
      closed.set(made.get());
    }

    @Override
    protected Page poll(Poll<Config> poll) {
      polled.set(true);
      return Page.last(List.of(), null);
    }
  }

  @SuppressWarnings("unchecked")
  static TriggerHost<Config> host(AtomicBoolean scheduleClosed) {
    Map<String, JsonNode> values = new ConcurrentHashMap<>();
    Context context =
        new Context() {
          public JsonNode get(String key) {
            return values.get(key);
          }

          public void set(String key, JsonNode value) {
            values.put(key, value);
          }

          public void delete(String key) {
            values.remove(key);
          }

          public JsonNode update(String key, UnaryOperator<JsonNode> change) {
            return values.compute(key, (k, v) -> change.apply(v));
          }

          public Set<String> keys() {
            return values.keySet();
          }
        };
    ScheduleSource schedule =
        (ScheduleSource)
            Proxy.newProxyInstance(
                StopWhileStartingTest.class.getClassLoader(),
                new Class<?>[] {ScheduleSource.class},
                (p, m, a) ->
                    m.getName().equals("every")
                        ? (Registration) () -> scheduleClosed.set(true)
                        : null);
    InvocationHandler h =
        (proxy, m, args) ->
            switch (m.getName()) {
              case "config" -> new Config();
              case "node" -> new NodeInfo("n", "n", "slow", "f", "f", "ns", "ns");
              case "context" -> context;
              case "schedule" -> schedule;
              case "now" -> Instant.now();
              case "hashCode" -> System.identityHashCode(proxy);
              case "equals" -> proxy == args[0];
              default ->
                  m.isDefault() ? InvocationHandler.invokeDefault(proxy, m, args) : (Object) null;
            };
    return (TriggerHost<Config>)
        Proxy.newProxyInstance(
            StopWhileStartingTest.class.getClassLoader(), new Class<?>[] {TriggerHost.class}, h);
  }

  @Test
  void aStopDuringStartedClosesWhatItMadeAndNothingPolls() throws Exception {
    Slow trigger = new Slow();
    AtomicBoolean scheduleClosed = new AtomicBoolean();
    TriggerHost<Config> host = host(scheduleClosed);
    Thread starting =
        Thread.ofPlatform()
            .start(() -> {
              try {
                trigger.start(host);
              } catch (Exception e) {
                throw new AssertionError(e);
              }
            });
    assertThat(trigger.inStarted.await(5, TimeUnit.SECONDS)).isTrue();
    Thread stopping = Thread.ofPlatform().start(() -> trigger.stop(host));
    Thread.sleep(100); // the stop is under way, waiting for started
    trigger.letStart.countDown();
    starting.join(5000);
    stopping.join(5000);
    assertThat(trigger.closed).isTrue();
    assertThat(scheduleClosed).isTrue();
    Thread.sleep(100);
    assertThat(trigger.polled).isFalse();
  }

  @Test
  void aStopBeforeStartMakesNothingAndNothingPolls() throws Exception {
    Slow trigger = new Slow();
    trigger.letStart.countDown();
    AtomicBoolean scheduleClosed = new AtomicBoolean();
    TriggerHost<Config> host = host(scheduleClosed);
    trigger.stop(host);
    trigger.start(host);
    assertThat(trigger.made).isFalse();
    Thread.sleep(100);
    assertThat(trigger.polled).isFalse();
  }

  @Test
  void aStartThatFailsAfterStartedClosesWhatItMade() {
    Slow trigger = new Slow();
    trigger.letStart.countDown();
    TriggerHost<Config> stale = host(new AtomicBoolean());
    @SuppressWarnings("unchecked")
    TriggerHost<Config> refusing =
        (TriggerHost<Config>)
            Proxy.newProxyInstance(
                StopWhileStartingTest.class.getClassLoader(),
                new Class<?>[] {TriggerHost.class},
                (p, m, a) -> {
                  if (m.getName().equals("schedule")) {
                    throw new com.modcron.node.TriggerDisabled("this listener was replaced");
                  }
                  return m.invoke(stale, a);
                });
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> trigger.start(refusing))
        .isInstanceOf(com.modcron.node.TriggerDisabled.class);
    assertThat(trigger.made).isTrue();
    assertThat(trigger.closed).isTrue();
    assertThat(trigger.polled).isFalse();
  }
}
