// SPDX-License-Identifier: Apache-2.0
package com.modcron.kit.testing;

import com.modcron.engine.Engine;
import com.modcron.engine.EngineBuilder;
import com.modcron.engine.HeapShares;
import com.modcron.engine.configuration.Connection;
import com.modcron.engine.configuration.Flow;
import com.modcron.engine.configuration.Node;
import com.modcron.node.Attachment;
import com.modcron.node.Field;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import com.modcron.testing.TestServices;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * A real engine with working memory sized as a server sizes it for this JVM's heap, for a plugin's
 * limit tests: {@code NodeHarness} counts no working memory, so a node that reserves before it
 * reads is never refused there, and a test of it at the smallest heap proves nothing. Here a
 * reservation is refused as on a server ({@code Overloaded}), so the test shows what the node does
 * then. Run it in a JVM of its own with {@link SmallHeap}.
 *
 * <p>As a server: the shares are the server's own ({@code HeapShares}, the one way a server and
 * {@code NodeHarness} give an engine its memory): the collector's headroom is a quarter of the heap
 * (at least 32 MB), and half of it is working memory, 16 MB at a 128 MB heap; the inboxes, the
 * context and the connections have what a server gives them (the connections about 7 MB at 128 MB:
 * long-lived connections, such as a Bluetooth discovery lease, are charged to it). Everything the
 * nodes send to the sink is noted
 * (payload and attachment sizes) and let go, so the test holds no bodies.
 *
 * <pre>{@code
 * try (SmallServer server = SmallServer.start(MyIn.class)) {
 *   server.node("a", "my-in", Map.of("base", fake.base())).toSink("a", "out");
 *   server.node("b", "my-in", Map.of("base", fake.base())).toSink("b", "out");
 *   server.deploy();                                    // both start, and poll, at once
 *   server.awaitArrived(6, Duration.ofSeconds(120));
 *   ... server.arrived() ...
 * }
 * }</pre>
 *
 * <p>Nodes that name a service get it as on a server, its secret fields filled in: give the
 * service's record class to {@link #start} with the node types, and the service to {@link
 * #service} before {@link #deploy}.
 */
public final class SmallServer implements AutoCloseable {
  /** What reached the sink: the payload and the size of each attachment, by name. */
  public record Arrived(JsonNode payload, Map<String, Long> attachments) {}

  /** The sink every node can be wired to: notes what it gets and keeps nothing else. */
  @NodeType(id = "kit-small-server-sink", name = "Sink", category = "general")
  public static final class Sink implements ProcessNode<Sink.Config> {
    public record Config(@Field String key) {}

    static final Map<String, List<Arrived>> ARRIVED = new ConcurrentHashMap<>();

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) {
      Map<String, Long> sizes = new LinkedHashMap<>();
      for (Map.Entry<String, Attachment> a : in.attachments().entrySet()) {
        sizes.put(a.getKey(), a.getValue().size());
      }
      List<Arrived> to = ARRIVED.get(host.config().key());
      if (to != null) {
        to.add(new Arrived(in.payload(), Map.copyOf(sizes)));
      }
      return Outputs.none();
    }
  }

  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String SINK_ID = "kit-sink";
  private final Engine engine;
  private final long workBytes;
  private final long connectionsBytes;
  private final String key = UUID.randomUUID().toString();
  private final List<Arrived> arrived = new CopyOnWriteArrayList<>();
  private final List<Node> nodes = new ArrayList<>();
  private final List<Connection> wires = new ArrayList<>();
  private final TestServices services = new TestServices();

  private SmallServer(Class<?>... nodeTypes) {
    // The shares a server works out for this heap, as it asks the JVM for it (one node deployed: the
    // sink; the server counts the nodes of its flow, a few KB each).
    HeapShares shares =
        HeapShares.of(
            Runtime.getRuntime().maxMemory(),
            HeapShares.askedHeap(),
            nodeTypes.length + 1,
            0,
            0,
            false,
            Map.of());
    this.workBytes = shares.workBytes(null);
    EngineBuilder builder = shares.applyTo(Engine.builder(), null);
    this.connectionsBytes = builder.connections().capacity();
    List<Class<?>> types = new ArrayList<>(List.of(nodeTypes));
    types.add(Sink.class);
    Sink.ARRIVED.put(key, arrived);
    try {
      engine =
          builder
              .classPathNodeTypes(false)
              .nodeTypes(types.toArray(Class<?>[]::new))
              .serviceCredentials(services.credentials())
              .build();
      engine.start();
    } catch (RuntimeException | Error e) {
      Sink.ARRIVED.remove(key);
      throw e;
    }
    nodes.add(node(SINK_ID, "kit-small-server-sink", Map.of("key", key), JSON));
  }

  /**
   * Starts an engine with these node types and service types (the record classes of the services
   * given to {@link #service}) and the sink.
   */
  public static SmallServer start(Class<?>... nodeTypes) {
    return new SmallServer(nodeTypes);
  }

  /** The working memory nodes may reserve: as a server at this heap. */
  public long workBytes() {
    return workBytes;
  }

  /**
   * The connections share: what every long-lived connection of the nodes is charged to, as a server
   * at this heap sizes it.
   */
  public long connectionsBytes() {
    return connectionsBytes;
  }

  /** The engine, for anything else a test needs. */
  public Engine engine() {
    return engine;
  }

  /** Adds a node of this type and config to the flow. */
  public SmallServer node(String id, String type, Map<String, ?> config) {
    nodes.add(node(id, type, config, JSON));
    return this;
  }

  /**
   * A service the nodes can name, as on a server: its settings in the configuration and its secret
   * fields (a token, a password) given to the nodes as from the server's encrypted secrets file, and blanked
   * in log lines. Its record class must be one given to {@link #start}.
   *
   * @throws IllegalArgumentException in words if its type was not given to {@link #start}
   */
  public SmallServer service(String name, Record service) {
    com.modcron.node.ServiceType t =
        service.getClass().getAnnotation(com.modcron.node.ServiceType.class);
    if (t == null) {
      throw new IllegalArgumentException(service.getClass().getName() + " has no @ServiceType");
    }
    boolean known =
        engine.monitor().serviceTypes().stream().anyMatch(info -> info.id().equals(t.id()));
    if (!known) {
      throw new IllegalArgumentException(
          "The service type "
              + t.id()
              + " is not in this engine: give "
              + service.getClass().getSimpleName()
              + ".class to SmallServer.start(...) with the node types");
    }
    services.service(name, service);
    return this;
  }

  /** The access token a node gets for an OAuth service given to {@link #service}. */
  public SmallServer accessToken(String serviceName, String token) {
    services.accessToken(serviceName, token);
    return this;
  }

  /** Wires an output of one node to another. */
  public SmallServer wire(String from, String output, String to) {
    wires.add(
        new Connection(
            from + "-" + output + "-" + to,
            new Connection.From(from, output),
            new Connection.To(to)));
    return this;
  }

  /** Wires an output of a node to the sink. */
  public SmallServer toSink(String from, String output) {
    return wire(from, output, SINK_ID);
  }

  /** Puts the flow in the configuration and deploys it: every node starts at once. */
  public void deploy() {
    services.putInto(engine);
    engine
        .configure()
        .putFlow(new Flow("kit-small", "default", "kit-small", "", nodes, wires, List.of()));
    engine.configure().deploy("test");
  }

  /** What has reached the sink so far, in order. */
  public List<Arrived> arrived() {
    return List.copyOf(arrived);
  }

  /** Waits until this many have reached the sink; false if the time ran out first. */
  public boolean awaitArrived(int count, Duration limit) throws InterruptedException {
    long end = System.nanoTime() + limit.toNanos();
    while (arrived.size() < count) {
      if (System.nanoTime() > end) {
        return false;
      }
      Thread.sleep(50);
    }
    return true;
  }

  private static Node node(String id, String type, Map<String, ?> config, JsonMapper json) {
    return new Node(id, null, id, type, json.valueToTree(config), null, null);
  }

  /** Stops the engine. */
  @Override
  public void close() {
    try {
      engine.close();
    } finally {
      Sink.ARRIVED.remove(key);
    }
  }
}
