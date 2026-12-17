# Replacement engine feasibility spike

This separate branch changes no application code. It evaluates TorrServer (GPL-3.0),
pinned at commit 248c2cf075aa7300980e741af8e7e1c9cd8f61e4. Upstream code is fetched in CI;
no binaries or private sources are included.

The pinned engine offers real RAM-backed piece storage and an Android build.
Its 64 MiB cache is a target, not a hard memory cap. The test samples actual allocated
piece buffers while verifying 192 MiB of synthetic data over local HTTP from two
loopback-only peers, with a backward and a forward Range read. The initial acceptance
threshold is a sampled peak of 112 MiB. This is not a measurement of total process RSS
or a promise about memory use on Chromecast. No trackers, external peers, or real
catalog items are used in this test.

The test HTTP handler uses the upstream cache and readers, not the complete upstream
server's routing, and the fixture is artificial binary data, not a decoded video.
The upstream HTTP range/buffer tests are separate. The ARMv7 job establishes compilation
only, not installation or runtime compatibility.

Next stage if both jobs pass: validate a loopback-only Android integration with a
licensed or self-produced video, including Media3 decoding, 30+ minutes of playback,
seek, pause/return, memory measurements and stable free data partition space. Retain
Bambi's existing interface and repository contract. No production APK should be
distributed simply because this feasibility workflow passes. If the cache exceeds
its limit or streaming stalls, investigate before integrating.
