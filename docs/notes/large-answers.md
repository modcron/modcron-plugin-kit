# Large answers with no length

An answer that does not say its length is read in pieces of 64 KB and then joined into one array, so for a moment it
takes twice its size. The server gives working memory from a share (64 MB on a 512 MB heap); more than the share it
gives to one holder alone.

**What went wrong.** A reader past the share gave its lease back each time it needed more, and asked again. Now and
then another reader was given the room in between. It went on alone, its memory counted, while the first waited with
everything it had read, counted by nobody. Two answers of 300 MB on a 512 MB heap: about 180 to 220 MB waiting and 250
to 290 MB being read, together about 470 MB, and the server ran out of memory (4 runs of 5).

**What the kit does now** (`AnswerMemory`):

- One large answer is read at a time. The one being read keeps its memory until its answer is closed.
- The next one asks the server for memory only after that, and after a wait of a fifth of the turn's length (`Turns`:
  the line of large readers). Had it asked before, the server would give it the room at once and hold smaller requests
  back until the whole line is read.
- Readers that wait hold no lease, since nothing is given alone while others hold any. They read on only slowly: 128
  KB every 5 seconds, 4 MB at most for an answer. So together they have about one share in the heap, and 5 MB each at
  most.
- The one being read counts what the waiting ones have read, in its own lease, again at each step and before the join.
- An answer is refused for good once twice what is read is more than the whole heap (256 MB read on a 512 MB heap):
  its pieces and the joined array can never both fit.

**What that means for a flow.** Large answers with no length come one after the other, per plugin (each plugin has its
own copy of the kit). While one is read, every node on the server that needs working memory waits for it or is
refused. A service may still drop the connection of an answer that waits for more than about 2.5 minutes, or one it
finds too slow. A GET is then tried again as after any lost connection; a call that may have been carried out is not,
and its error says so.

**What it costs other nodes.** On a server with 512 MB, a node that asked every second for a JSON answer of 5 MB was
compared with and without this change, in nine rounds of each, in turn. Beside one answer of 120 MB sent at 4 MB a
second it got 528 of 540 with the change and 525 without. Beside two it got 514 with it and 518 without, 55 and 56 of
60 in the worst round. That small loss is accepted: both large answers arrived in every round (18 of 18, against 8 of
18), and the server no longer ends with two answers of 200 to 300 MB.

**The wait in line and a node's time limit.** The time a processing node stands in line counts towards its time limit
for a message (10 minutes by default); a wait for the server's memory does not. `host.sleep` would not count either,
but a message whose node is stopped during it is handled again later, and a call that was already sent would be sent
twice.

**Why a waiting answer is read on.** Without that, a service that drops a connection unread for 20 seconds dropped 13 in
one run of eight GETs of 60 MB at 4 MB a second (4 before the change), and over three runs each of three kinds of
POST, 28 of 60 answers were lost (15 before the change).

**Why 128 KB at a time.** With 64 KB every 5 seconds a few connections were still dropped after 20 seconds unread (2
of 64 answers of 20 MB to a POST). The likely reason, not measured: once its buffer is full, a Linux receiver lets the
sender go on only when about a sixteenth of it is free, 384 KB of the 6 MB a connection's buffer may grow to. That
takes 30 seconds at 64 KB, and 15 at 128 KB. With 128 KB no answer was lost: none of 144 in 21 runs of the three kinds
of POST, where the kit without the change lost 32 of 144.

**Where the figures come from.** Tests on a 512 MB heap, without a real service. "What went wrong" and "before the
change": the kit without any of this. The 13 connections and 28 answers: the kit with answers read one at a time, but
the waiting ones not read on. The 2 of 64: with those read on by 64 KB.

**Considered and left out (neither was run).** Growing the held lease while waiting for room: when all holders wait
for each other the server refuses the one that holds least, so of eight readers most would be refused. Keeping the
turn alone, without the refusal at half the heap: one reader could still take the heap up to its end beside what the
others hold.
