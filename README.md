# modcron-plugin-kit

A small Java library for people writing [Modcron](https://github.com/modcron) plugins. You shade it into your plugin's jar. It gives you three things that every plugin talking to a web service needs, so you don't have to write them again:

**Getting it:** the kit compiles against the [Modcron Node API](https://github.com/modcron/modcron-node-api) 0.6.0 (the version this source's pom names; another is set with `-Dmodcron.node-api.version`; install the jar from the [releases page](https://github.com/modcron/modcron-node-api/releases), as its README describes). The kit is in no Maven repository yet, and it cannot be built from outside yet: its build needs Modcron's test harness (`modcron-node-testing`), which is not public yet (Maven resolves test-scope dependencies even with the tests skipped).

- **`KitHttp`**: an HTTP client for one service that keeps Modcron's *house rules* (below).
- **`PollingTrigger`**: the skeleton of a trigger that asks a service for what is new, again and again, without losing or repeating an item.
- **`modcron-plugin-kit-testing`**: a stand-in service (`FakeService`), a ready-made test matrix for pollers (`PollerMatrix`) and a small-heap test helper (`SmallHeap`), for your tests.

It is not part of the Modcron Node API and has its own version. It depends only on the JDK, the Node API and Jackson, and the server provides the last two. The words it uses are in [GLOSSARY.md](GLOSSARY.md).

**Needs Node API 0.10 or newer** (`NodeHost.statusText`, used for a service that is not set up yet; `host.httpClient(TlsTrust)` and `host.simulating()` came earlier).

## Add it to your plugin

```xml
<dependency>
  <groupId>com.modcron</groupId>
  <artifactId>modcron-plugin-kit</artifactId>
  <version>0.1.0-SNAPSHOT</version>
</dependency>
<dependency>
  <groupId>com.modcron</groupId>
  <artifactId>modcron-plugin-kit-testing</artifactId>
  <version>0.1.0-SNAPSHOT</version>
  <scope>test</scope>
</dependency>
```

**Shade and relocate it** into your jar, so two plugins built on different versions of the kit never share its classes:

```xml
<plugin>
  <groupId>org.apache.maven.plugins</groupId>
  <artifactId>maven-shade-plugin</artifactId>
  <configuration>
    <artifactSet><includes><include>com.modcron:modcron-plugin-kit</include></includes></artifactSet>
    <relocations>
      <relocation><pattern>com.modcron.kit</pattern><shadedPattern>com.example.myplugin.kit</shadedPattern></relocation>
    </relocations>
  </configuration>
  <executions><execution><phase>package</phase><goals><goal>shade</goal></goals></execution></executions>
</plugin>
```

Relocate it under your plugin's own package (the first two parts of your node types' package, such as `com.example`), so the server reads the kit's classes as yours.

## The house rules (`KitHttp`)

| Rule | What the client does |
|---|---|
| **No resend once sent** | Only a GET, HEAD or OPTIONS is sent again once it may have reached the service. A POST, PATCH, PUT or DELETE is never, by its method: after a timeout, a lost connection or a 5xx, its error ends "the request may or may not have been carried out (not repeated, as it is not safe to repeat)". A request that changes nothing (a POST that searches) is marked `.readOnly()`, and one that may be sent twice with the effect of once (a PUT that sets a value, a part of an upload the service takes again) `.idempotent()`: those are sent again, as a GET is. What may be sent again (GET, HEAD, OPTIONS, and the marked) is tried again after 502, 503, 504, a timeout or a lost connection. Anything is tried again when the connection was never made. Java's own HTTP client sends a **GET or HEAD** again by itself when the service drops the connection with no answer (up to 5 attempts within moments; the setting is the JVM's, shared with redirects, and cannot be switched off for one client), so **a GET or HEAD lost on the connection is the kit's last try for that call** (a service that always drops is asked at most 5 times; a time-out is not that case and is tried again as usual). Java never sends any other method again. **Don't use GET for something that mustn't happen twice** (a trigger link, a device toggle). `SentOnceTest` holds all of it. |
| **Throttling** | A 429 is tried again for any method (the service did nothing), after `Retry-After` or 1, 2, 4 … s; at most 60 s a wait and 5 tries in all. A longer wait asked for is not waited: the error says how long (`CallFailed.retryAfter()`). A service that says its wait in the error answer instead (Telegram's `parameters.retry_after`) is read with `.retryAfterFrom(answer -> Optional<Duration>)`; `Retry-After` wins when both are there. |
| **Answer caps** | An answer is read as far as the server's working memory has room for it (none of the kit's own caps; a plugin may set one where the service documents a limit; 50 MB when asked for as an attachment), counted in the node's working memory as it is read; `json()` counts the tree the answer parses to before it parses it. More than the server has room for is an error in words, never an out-of-memory. An error answered with a web page (`text/html`, or a body starting with a tag other than `<?xml`: a proxy's 502 page, a web server at a wrong address) is said as "Example's address answered with a web page, not Example (HTTP 502, 3,412 bytes): check the address", with none of the page in the words, logs, alarms or `CallFailed.answer()`. An answer larger than the server's share of working memory waits (up to the call's time limit) to be given its memory alone, whether it says its length or not. Large answers that do not say their length are read one at a time, and one of more than half the server's heap is refused ([why](docs/notes/large-answers.md)). |
| **Paths** | Every call stays under the service's base address: same scheme, host and port, no `..`, no encoded slash, no user info. A redirect is not followed. |
| **Secrets** | Keys, passwords and tokens you give it are blanked in every error, log line and error answer it writes. |
| **Waits** | Go through the waits you give it (`host::sleep`, or a trigger's own), so a stop ends them at once. |
| **Simulated** | When the node is simulated (the UI's preview, `host.simulating()`; `Builder.simulating(true)` for a client made with `KitHttp.builder`), each call is tried once and never waits; the error says what a real run would do ("… asked us to wait 30 seconds; a real run would wait and try again"). |
| **The server's proxy and trust** | It is built from `host.httpClient(…)`, so it goes through the server's outbound proxy, signs in to it, and trusts what the server trusts. |

**A service's own words.** By default an error answer is quoted as it came ("Example answered 403 Forbidden: {…}"). A service that explains itself in its answer can be put in its own words with `.errorWords((status, answer) -> words)`, such as "Telegram answered 403: Forbidden: bot was blocked by the user" from Telegram's `description`; null keeps the kit's. The failure keeps its kind, status, wait and "may have been carried out", the kit still adds the tries, the wait and "may or may not have been carried out" after the words, and every secret it knows is blanked in them.

Every failure is a `CallFailed` (a `NodeError`) whose `kind()` says what happened: `UNREACHABLE`, `CERTIFICATE`, `NO_ANSWER`, `THROTTLED`, `UNAVAILABLE` (5xx), `SIGN_IN_REFUSED` (401, 403), `REFUSED` (other 4xx), `TOO_LARGE`, `NOT_JSON`, `NOT_ON_SERVICE` or `STOPPED`. `kind().outage()` is true for `UNREACHABLE`, `NO_ANSWER`, `THROTTLED` and `UNAVAILABLE`. `CERTIFICATE` (the service's certificate is not trusted or not for its address) is decided from the cause's type, never tried again, and says nothing was sent; any TLS handshake failure is "nothing was sent" (a POST says so too). `KitHttp.of(host, HttpClient.Builder, base)` makes a client from a builder of your own (a pinned `sslContext`) that keeps the host's memory, log, waits and `simulating`. `mayHaveBeenCarriedOut()` is true when a call that is not safe to repeat may have reached the service. When a request that is not safe to repeat has been sent and its answer then cannot be read (too large, the connection broke, no working memory to read it, not JSON), the words say "was sent and may have been carried out; its answer could not be read (reason); check before sending it again". `CallFailed.sentWords(sent, reason)` and `CallFailed.sentButUnread(...)` give the same words for a plugin's own protocol.

### In a processing node

```java
@Override
public Outputs onMessage(Message in, NodeHost<Config> host) throws NodeError {
  try (KitHttp http = KitHttp.of(host, "https://api.example.com/v1")
          .service("Example")                       // its name in errors and log lines
          .secretHeader("X-Api-Key", host.secret(host.config().keySecret()))
          .build();
      KitAnswer a = http.send(KitRequest.post("/messages").json(in.payload()))) {
    return Outputs.to("out", in.withPayload(a.json()));
  }
}
```

`KitHttp.of(host, base)` takes the node's working memory, log, clock, waits (`host::sleep`) and "simulated" from the host. Only a processing node's handler can wait on the host: a trigger gives the client its own waits, `.waits(...)`, and a `PollingTrigger` makes its client with `client(host, base)`, which does. `KitHttp.of(host, base, TlsTrust.UNVERIFIED)` gives a client that does not check the server's certificate, only to a node whose type says `skipsTlsChecks` for its config.

`.beforeTry((request, attempt) -> ...)` runs before every try of a call, the first and each one sent again, and waits as `waits` does: a service's own rate limit takes its turn each time, so a call that is tried again does not get past it. A stop that ends the hook ends the call as stopped.

**Close the client** (try-with-resources, or in `stop`). Clients made with `KitHttp.of` share one JDK client per trust with every other one in your plugin: one selector thread and one connection pool, so nodes calling the same service reuse connections. The last client to close shuts it down, so no thread of it keeps your plugin's classes alive after the plugin is replaced. The shared client is made from the host's builder when the first client of its trust is built: a change to the server's outbound proxy reaches it once every client of that trust has closed (the nodes stopped or redeployed), and two engines in one JVM (tests with two harnesses open at once) share it.

**Uploads are streamed.** `KitRequest.body(() -> stream, length, contentType)` reads a body as it is sent, never held whole, and `Multipart.form().field(name, value).file(name, fileName, attachment)` builds an upload form streamed part by part from an attachment's `openStream()`: an upload costs no memory beyond the file the node already has, and nothing more is reserved. The source is opened once per try: once for a POST, which is never sent again once it may have arrived, and again only after a 429 or a connection never made. `FakeService.keepBodies(bytes)` keeps a test's fake from holding a large upload (it counts it in `Seen.size()`).

**Close the answer** too: its body is held in the node's working memory until then. `a.json()` parses it (growing the working memory first), `a.bytes()` and `a.text()` give it as it came, and `a.attachTo(message, name)` or `a.attachment(name)` makes it an attachment without a copy: the way to pass on a large file.

Signing in with OAuth: `.bearer(Tokens.of(host, serviceName))` signs every try with the server's current token; a 401 to a call that is safe to repeat asks for a fresh one and tries once more.

### Inbound triggers: `FlowBusy`

A webhook or WebSocket trigger whose emit the engine refuses because the flow has no room for it (`Overloaded`) tells its caller to come back, as HTTP In and WebSocket In do: `reply.send(busy.answer(host.log(), e))` answers 503 with `Retry-After: 5` and the code `flow-busy`, naming no node; `busy.close(host.log(), e, connection)` closes a WebSocket with 1013. Keep one `FlowBusy` per node instance.

## Polling triggers (`PollingTrigger`)

You write one look at the service; the kit does the rest.

```java
@NodeType(id = "example-in", name = "Example In", category = "triggers")
public class ExampleIn extends PollingTrigger<ExampleIn.Config> {
  public record Config(@Field String base, @Field(defaultValue = "60") Integer pollSeconds,
                       @Field(kind = FieldKind.SERVICE, serviceType = "example-account") String account) {}

  private KitHttp http;

  @Override protected Duration interval(Config c) { return Duration.ofSeconds(c.pollSeconds()); }
  @Override protected String serviceName(Config c) { return "Example"; }

  @Override protected void started(TriggerHost<Config> host) {
    http = client(host, host.config().base()).service("Example")   // with the trigger's waits, which a stop ends
        .bearer(Tokens.of(host, host.config().account()))
        .build();
  }

  @Override protected void stopping(TriggerHost<Config> host) { if (http != null) http.close(); }

  @Override protected Page poll(Poll<Config> poll) throws Exception {
    long after = poll.firstRun() ? 0 : poll.place().asLong();
    try (KitAnswer a = http.send(KitRequest.get("/updates").query("after", "" + after))) {
      JsonNode body = a.json();
      List<Page.Item> items = new ArrayList<>();
      for (JsonNode u : body.path("items")) items.add(Page.Item.of(u.path("id").asString(), u));
      return new Page(items, body.path("next"), body.path("more").asBoolean());
    }
  }
}
```

What the kit does for you:

- **The saved place** (cursor, token, offset) is kept in node context under `kit.place` and written only after every item of its page was sent. An item sent whose place could not be saved yet (the trigger was disabled part-way, the flow was busy, context was full) is remembered by its key and not sent again. An older version's place is taken over through `upgradePlace`.
- **One poll reads all there is,** page after page, while the service says there is more. Each page's items are sent, and its place saved, before the next page is read, so a flow with no room slows the reading down. A poll ends early after 100 pages in a row that bring it no further (no item sent, or the place not moved); a poll by hand reads at most 100 pages in all, because its caller waits.
- **Trouble, told apart by who can end it:** a service that *cannot be reached* (no connection, a dropped one, a call that ran past its time limit, TLS) raises the alarm and is tried again for ever, at most every minute; one that answers *"not now"* (429, 5xx, 408, 409, 423, 425, a web page or cut JSON, any error the kit does not know) likewise, at most every 15 minutes and not before the time it asks for in `Retry-After` (up to those 15 minutes); where *an operator must change something* (403, 404, 410 and any other 4xx, an answer too large) the alarm says so and the trigger tries again for ever, at most every 5 minutes. Only a *refused sign-in* (401) is not tried for ever, because an account can be locked after wrong sign-ins: the alarm goes up at once, and after 5 refusals of the same credentials the trigger makes no more calls until the service's settings change (an outage in between does not start the count again). The tries are spread: the second after one interval, the others over 16 intervals and 331 s (21 min 31 s at 60 s; `PollingTrigger.givesUpAfter`), so a service that refuses for some minutes is ridden out. At an interval of 150 s or more the trigger does not give up: it tries at every interval, the alarm says so, and the log says it once. It looks at every tick, also between two tries, so a corrected password is tried by itself, with no reset, and gets 5 tries of its own. A renewed OAuth access token is not a correction: it gets one try, and the count stays. For this, write `signsInWith(host)`: return the service's settings record (`host.service(name, type)`), or for OAuth a record of the access token; the kit keeps a salted fingerprint of it in memory only. It must be what the next poll signs in with: a trigger that reads its service once, in `started`, must take over the changed settings before its next call, else the old password goes out 5 times more. `PollerMatrix` checks this for a service with an access token (`account`); for a password or key, write a test of your own that counts the calls with the old one after the correction. `credentialName(config)` is what the alarm calls it ("password or key"; null for OAuth, which is signed in again). Where "Correct the password or key" would be wrong, write `refusedAdvice(host, refusal)`: your sentence on what to do, such as "The service has no password: set one in Settings › Services." If the credentials were right all along, nothing changes: reset the node, or start a poll by hand. A trigger that does not write `signsInWith` stops after the same tries until a reset, a restart or a poll by hand that works; on a server of Node API 0.25 or newer it is hard failed instead, until a reset, a deploy that changes it or an update of its plugin (a server restart starts it once more). A service that is *not signed in* (the server's `NeedsSigningIn`: never signed in, signed out, or the renewal of its token refused) counts nothing: no call is made, the alarm says to sign in, and the first poll after that goes on by itself. A poll comes with the tick nearest to the end of a wait, so a longer interval wins. A *busy* server (no working memory, the flow has no room, context full) raises the alarm and tries again next poll, counting nothing. A service *not set up yet* (the poll throws `NotSetUp` with the node's own words, such as "Telegram is not set up yet: the bot service 'My bot' needs its bot token.") puts those words in the node's status (no alarm: nothing is wrong), waits (at most 1 min) and never gives up; the status is cleared at the first poll that works. The status line is `NodeHost.statusText`, so the kit needs Node API 0.10 or newer. Override `trouble(e)` to sort a failure of your own.
- **Alarms** clear on the next poll that works, at its first page that brings it further. **Waits** grow 2, 4, 8 … s with jitter, never shorter than what the service asked for.
- **Long polling.** A service that holds a poll open until something is new (Telegram's `getUpdates` with a timeout) says so with `longPolls(config)`: while all is well the trigger polls again as soon as a poll returns, on a thread of its own, not at the next tick; a poll that sent nothing and came back at once is followed by a wait of at least 1 s (`MIN_LONG_POLL_GAP`), so a misbehaving service is not asked again and again. In trouble it goes back to the ticks of its interval and the waits, alarms and failing above, unchanged, and to the loop at the next poll that works: the interval is then the step of its retries. A stop ends a poll the service holds open at once, and so does a trigger by hand, which then polls at once (the place stays and nothing is sent for the ended poll, so nothing is lost or sent twice); a poll whose service has answered with items is waited for while it sends them: call `poll.answered()` as soon as the long poll's call returns with items, before further calls such as fetching their files (else it counts as answered when `poll` returns). `PollerMatrix.longPolls()` adds three rows for it (at once, no busy loop, quick stop).
- **The first poll is at once,** on a thread of the trigger's own, after a server start, a deploy and an enable alike; the engine's ticks follow, the first one interval after the start. That first poll is not made inside the engine's call into the node, so what the engine keeps of a call (such as the HTTP it sent) is not attributed to the node for that poll. In long-poll mode the polls of the loop run on a thread of the trigger's own too: a tick must return, and the loop lasts as long as all is well. A plugin that extends `PollingTrigger` needs to do nothing for this. A schedule made by hand has no tick due at once after an enable: a trigger that must run as soon as it starts runs once in its own `start()`, as `PollingTrigger` does.
- **Disabled and stopped:** a disabled trigger polls no more; after an enable it polls at once from the saved place, as after a server start or a deploy. A stop ends a poll's waits at once and the poll between two pages. **Triggered by hand:** one poll now, under the same lock as the scheduled ones (in interval mode, `AlreadyBeingTriggered` while a poll runs; in long-poll mode, see above).
- **A page can bring its working memory.** Return `page.holding(lease)` with the lease your poll reserved for the items and the place: the trigger closes it once the items are sent and the place is saved, or when that fails. Without it, what the page holds is counted by nobody from the moment `poll` returns. Do not close the lease yourself after that; a poll that throws still closes its own.
- **A large body** goes on as an attachment: `Page.Item.of(id, payload).with(answer.attachment("file.pdf"))`.

## Testing (`modcron-plugin-kit-testing`)

- **`FakeService`**: a stand-in HTTP service on 127.0.0.1. Script answers per method and path (`on`, `override`), read what it got (`seen`, `trail`), hold an answer back on a clock you move (`Answer.after`), drop the connection (`dropped`), never answer (`silent`), or send a body of any size without holding it (`generated`, with or without its length). `proxy()` and `baseThroughProxy(host)` pair it with the Node API's `TestProxy`, so a test proves the calls go through the server's proxy.
- **The poll at start in `NodeHarness`:** the poll at once runs on a thread of its own, so after `start()`, `restart()` or `enable()` wait for it (`PollingTrigger.noRoundUnderWay()` or your own count); `h.advance(interval)` is the next tick. `PollerMatrix` does this itself.
- **`PollerMatrix`**: the outage, sign-in, operator, disabled, first-run and upgrade cases (a row for each of these cases) against your `PollingTrigger`, in a real engine. Each row breaks the poll call while a new item waits, moves the clock, mends it, and checks the alarm, the crashes and that the item was sent exactly once.

  ```java
  PollerMatrix.of(ExampleIn.class)
      .harness(fake -> NodeHarness.of(TestExampleIn.class)     // waits() that does not wait
          .config(Map.of("base", fake.base(), "account", "acc"))
          .service("acc", new ExampleAccount("id")).accessToken("acc", "tok"))
      .script(fake -> fake.on("GET", "/updates", feed::answer))
      .pollCall("GET", "/updates")
      .newItem(fake -> feed.add())
      .account("acc")
      .run();                                                   // throws naming every failed row
  ```

- **A test to copy:** `SmallestServerTemplateTest` (in the kit's own tests) reads a web service's answer on `NodeHarness.of(MyNode.class).smallestServer()`, the harness with the shares of a 128 MB server (16 MiB of working memory, about 34 MiB of inboxes, 4 MiB of context). A plain `NodeHarness` counts no working memory, so a node that reads too much is never refused there; with `smallestServer()` the test meets the refusals a node meets on the smallest server, in the words it will use. It needs no JVM of its own, but it gives the shares of a 128 MB server, not its heap (the test JVM is full size): it complements `SmallHeap` and `SmallServer` (below) and does not replace them, which a limit that has to hold at a real 128 MB heap also needs.
- **`SmallHeap`** and **`SmallServer`**, for limit tests: `SmallHeap` runs a `main` of yours in a JVM of its own at `-Xmx128m`, the smallest server Modcron is made for, and tells you whether it ran out of memory. In that `main`, `SmallServer` is a real engine whose memory shares are the server's for the heap (16 MB of working memory and about 7 MB for long-lived connections at 128 MB; `connectionsBytes()` tells the latter): `NodeHarness` counts no working memory, so a node is never refused there, and a limit test in it proves little. Add your nodes, wire them to its sink (which notes each message's payload and attachment sizes and keeps nothing else), deploy, and wait for what arrives. Nodes that name a service get it as on a server, secret fields filled in: give the service's record class to `SmallServer.start(...)` with the node types and the service to `server.service(name, record)` before `deploy()`. The kit's own `SmallHeapTest` runs two pollers reading answers of 10 MB at once this way and checks that every item arrives whole.

  ```java
  try (SmallServer server = SmallServer.start(MyIn.class)) {
    server.node("a", "my-in", Map.of("base", fake.base())).toSink("a", "out");
    server.node("b", "my-in", Map.of("base", fake.base())).toSink("b", "out");
    server.deploy();                                         // both start, and poll, at once
    server.awaitArrived(6, Duration.ofSeconds(120));
    System.exit(server.arrived().size() == 6 ? 0 : 1);
  }
  ```

- `NodeHarness.Builder.simulating(true)` (Node API) makes `host.simulating()` true, so you can test what your node does when simulated.

## Build

Needs Java 26 or newer and Maven: `mvn verify`. (`mvn verify -Dkit.test.excluded=` runs the long tests with very large answers too.) It compiles against the [Modcron Node API](https://github.com/modcron/modcron-node-api) (`com.modcron:modcron-node-api`; its [releases page](https://github.com/modcron/modcron-node-api/releases) has the jar and the `mvn install:install-file` command in its README). Its tests (and the `testing` module's) run on Modcron's engine and test harness (`modcron-node-testing`), which are not public yet, so the full `mvn verify` cannot be run from outside yet.

## Licence

Apache License 2.0, see [LICENSE](LICENSE) and [NOTICE](NOTICE). Copyright 2026 Luumo Factory Limited.
