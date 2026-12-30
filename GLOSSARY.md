# Glossary

The words this library uses in its code, errors and docs. Modcron's own words (node, trigger, flow, service, alarm,
context, working memory) mean what the Modcron Node API says they mean.

**Answer** — What a service sends back to a call: a status, headers and a body. _Avoid_: response (except for the JDK's
own `HttpResponse`).

**Answer cap** — The most bytes of an answer a client reads, when the plugin sets one (where the service documents a
limit); an answer has none by default: it is read as far as the server's working memory has room for it and for the
tree its JSON parses to. 50 MB for an answer asked for as an attachment (the attachment cap). A larger answer, or one
the server has no room for, is an error in words, never an out-of-memory. _Avoid_: limit, max size.

**Turn** — A node's right to read one answer that is larger than the server's working memory: only one such answer is
read at a time in each plugin, until it has been read. The others wait for their turn and read on only a little meanwhile.
_Avoid_: lock, queue.

**Busy** — The server is short of room for a poll: no working memory, the flow has no room, or the context full. The
trigger raises its alarm, keeps its saved place and tries again next time, counting nothing towards failing.

**Base address** — The address of a service's API, such as `https://api.example.com/v1`. Every call stays under it:
same scheme, host and port, a path under its path, no `..` or encoded slash, no user info. _Avoid_: base URL, endpoint.

**Call** — One request to a service with all its tries. _Avoid_: request (for the whole), hit.

**Cannot be reached** — The outage in which no whole answer came: no connection, a dropped one, a time limit passed,
TLS failed. Tried again at most every minute.

**Credentials** — What a trigger signs in with, as a person sets it in the service: user name, password, key or token, with
the address they are for. The kit keeps a salted fingerprint of them, in memory only. _Avoid_: login (for the settings).

**Flow busy** — The engine refused a trigger's emit because the flow has no room for it (`Overloaded`). An inbound trigger
tells its caller with 503 and `Retry-After` (or WebSocket 1013), the code `flow-busy`, naming no node.

**House rules** — The rules every Modcron plugin keeps for HTTP calls: no resend once sent, throttling, answer caps,
paths under the base address, secrets blanked, waits a stop ends.

**Item** — One thing a poll found that becomes one message, with a key that tells it from the others at its place.
A large body goes with it as an attachment made from the answer's working memory, without a copy.

**No resend once sent** — A call that is not safe to repeat (POST, PATCH) is never sent again once it may have reached
the service. It is sent again only when it provably never arrived, or the service said it did nothing (429). Its error
says it may or may not have been carried out. _Avoid_: idempotent retry (in prose).

**Not now** — The outage in which something answered, but not with what was asked for: throttling, a 5xx, 408, 409, 423
or 425, a web page, or an error the kit does not know. The wait grows to at most 15 minutes and is never shorter than
the service asks for, up to that maximum. _Not the core's Not now (a message handed back to its inbox)._

**Not signed in** — The server holds no sign-in for the service: nobody has signed it in, it was signed out, or the
renewal of its token was refused. No call is made, so it is no refused sign-in and counts nothing. The alarm says to
sign in, and the trigger goes on by itself after that. _Avoid_: signed out (for all three), needs authentication.

**Operator must change something** — The service refused what the node asks for (403, 404, 410, 400), or the node's
settings cannot be used. The alarm goes up at once and says what to change; the trigger tries again at most every 5
minutes and never gives up.

**Outage** — The service cannot be reached, or it answers "not now". A trigger raises its alarm and keeps trying until
a poll works; it never gives up. _Avoid_: downtime, error (for this kind).

**Page** — What one look at a service found: the items, in order, and the place after them.

**Poll** — One look at a service for what is new, from the saved place; it reads page after
page while there is more.

**Refused sign-in** — The service answered 401 or refused the sign-in. The alarm goes up at once. After 5 refusals of
the same credentials, spread over some minutes, the trigger makes no more calls until they change, and its alarm stays:
trying again can do harm, as an account can be locked after wrong sign-ins. Changed credentials are tried by themselves
and counted anew; a renewed access token gets one try. At an interval of 150 s or more the trigger does not give up. A trigger
that does not say what it signs in with stops polling instead, until it is started again; on a server of Node API 0.25
or newer it is hard failed. An outage in between does not start the count again; a poll that works does, and so does an
answer that an operator must change something. _Avoid_: auth error, unauthorised.

**Safe to repeat** — Sending it twice has the effect of sending it once: GET, HEAD, PUT, DELETE and OPTIONS.

**Saved place** — Where a polling trigger is in a service's stream (a cursor, a token, an offset), kept in node
context under `kit.place`. Written only after every item of its page was sent. _Avoid_: cursor, checkpoint, offset (as
the general word).

**Shared client** — The one JDK HTTP client per trust (checking the server's certificate, or not) that every client
a plugin makes with `KitHttp.of` uses. Each holds it until closed; the last to close shuts it down.

**Simulated** — A node run on one message to show what it would do, with nothing delivered onward (Modcron's
simulate, the UI's preview; `host.simulating()`). A simulated node's client tries each call once, never waits, and says
in words what a real run would do; it never does more than a real run. _Avoid_: test run, dry run.

**Throttled** — The service answered 429: slow down. It did nothing, so any call is tried again after the time it asks
for (Retry-After), at most 60 s a wait and 5 tries.

**Try** — One sending of a call. A call has at most 5 tries. _Avoid_: attempt (in prose), retry count.
