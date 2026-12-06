# Tests on real networks

Phase 7 of [internet-sync.md](internet-sync.md): the synchronization over the internet measured on
the devices of the maintainer, on networks that are not the same Wi-Fi. Everything below is run by
the maintainer; the results go into the table at the end and into "Phase 7 results" of the plan.

## Before

1. **The same build on every device**, from the branch holding the measures (`feat/real-networks`,
   or `main` once merged): the devices must agree on the protocol (`PROTOCOL_VERSION` 6, ALPN
   `pageboard/sync/6`), and only these builds have the report of the internet.
   * Mac: `./gradlew :pencilnotes-desktop:run` with a data directory of its own, never
     `~/.pencilnotes`:

     ```bash
     JAVA_TOOL_OPTIONS="-Dpageboard.dataDir=$HOME/pencilnotes-network-test" ./gradlew :pencilnotes-desktop:run
     ```

   * iPhone or iPad: PencilNotes from Xcode (`apps/pencilnotes/iosApp`), on the device.
   * Android tablet: `./gradlew :pencilnotes-android:installDebug`.
2. **A document made for the tests** (a few pages of strokes, an image of a few MB), shared from the
   Mac and joined from the other device while both are still on the same Wi-Fi. Nothing of the real
   notes is needed.
3. **The relay.**
   * Your own (`tools/relay/README.md`): its address and token in the sharing dialog of each device
     ("Over the internet", "Relay address", "Access token", "Use this relay"). Note `curl https://<relay>/healthz` before the tests.
   * Without one: leave the address empty, the public relays of n0 are used (rate-limited: the
     times through the relay are not representative, say so in the results).
4. **Turn the local network off for the tests**: the local network is tried first and would win on
   the same Wi-Fi. Put the other device on mobile data, or on another network (see the scenarios).

## How to take a measure

For each scenario:

1. Close PencilNotes on both devices. Put them on the networks of the scenario.
2. Open PencilNotes on the Mac first, then on the other device, and open the test document on both.
   Note the time (to the second) when the second one opened.
3. Draw a stroke on each device, check that it reaches the other.
4. Insert the image of a few MB on one device, note how long it takes to appear on the other.
5. Wait one minute, then on **each** device: the sharing dialog of the document, "Check the
   connection", then "Copy". Paste each report in a text file named after the scenario and the
   device (`s1-mac.txt`, `s1-iphone.txt`).
6. Optional, the relay of your own: its traffic before and after
   (`ssh <machine> "curl -s localhost:9090/metrics | grep -E 'bytes_(sent|recv)'"`).

The lines "To … about …" of the reports are what to copy into the table: "open in" (the
connection), "authorized in" (the device proven and admitted), "direct after" (or "through the
relay only"), the bytes through the relay and directly, and the round trip now. Each connection is
measured on the device that opened it: look at both reports.

## Scenarios

| # | Mac | Other device | What it shows |
|---|---|---|---|
| S1 | home Wi-Fi | iPhone on mobile data (Wi-Fi off) | the main case: hole punching through the carrier |
| S2 | home Wi-Fi | iPad or tablet on the university Wi-Fi | a network with a strict firewall: relayed? |
| S3 | the Wi-Fi of another home | iPhone on the home Wi-Fi | two home routers |
| S4 | home Wi-Fi | iPhone on mobile data, then the Wi-Fi of the home turned on while the document is open | a change of network: the connection made again, how long |
| S5 | home Wi-Fi | iPhone on mobile data, PencilNotes in the background 5 minutes, then in front | the background of iOS: how long to come back |
| S6 | as S1, for one hour, a lecture recorded on the Mac | iPhone on mobile data | the battery: iOS Settings → Battery (PencilNotes, the last hour), Activity Monitor → Energy on the Mac |

## Results

Fill one row per scenario (and per connection when there are several):

| # | Date | Relay (own / n0) | Open in | Authorized in | Direct after | Through the relay (sent / received) | Directly (sent / received) | Round trip | The image took | Notes (battery, a failure, the background) |
|---|---|---|---|---|---|---|---|---|---|---|
| S1 | | | | | | | | | | |
| S2 | | | | | | | | | | |
| S3 | | | | | | | | | | |
| S4 | | | | | | | | | | |
| S5 | | | | | | | | | | |
| S6 | | | | | | | | | | |

What to look for, and to report into the plan:

* how many connections go direct, and after how long;
* the traffic through the relay against the direct one (what the machine of the relay will carry);
* whether port mapping (UPnP, PCP) on the desktop would help ("Left for later" of the plan): the
  scenarios that stay relayed;
* the time to come back after a change of network and after the background;
* the battery of an hour connected.
