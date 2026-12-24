# Enable BIP 157/158 Compact Block Filters on Your DigiByte Node

**Who this is for:** anyone running a DigiByte Core **9.26** full node on
Linux, Windows, or macOS who wants to help mobile SPV wallets sync
privately. Five-minute config change, one restart, then a few hours of
passive index building.

## TL;DR

Add these two lines to your `digibyte.conf` and restart the node:

```
blockfilterindex=basic
peerblockfilters=1
```

Wait a few hours for the filter index to build, and make sure port **12024**
is open to the internet ([how to open and test it](#open-port-12024)). A node
that nobody can reach helps no phone, however well it is set up.

## Ports: no new ones

Compact filter messages travel over the existing DigiByte P2P protocol
on the same TCP connection as block and transaction messages. Mainnet
stays on 12024, testnet on 12033. The only wire-visible difference after you enable the flags is
that your node's version handshake advertises an additional service
bit (`NODE_COMPACT_FILTERS`, 0x40) alongside `NODE_BLOOM` / `NODE_NETWORK`.
Mobile SPV clients check that bit and know they can request filters
from you.

If your node already accepts inbound connections on 12024, you're
already reachable for filter serving. If you are not sure, or it runs at home
behind a router, see [Open port 12024](#open-port-12024).

## If you use the desktop app (Windows, macOS or Linux)

The commands in this guide are for a terminal. In the DigiByte Core window, open
**Window → Console** instead, and type the command **without** `digibyte-cli` and
without the `| grep …` part, then look for the line yourself. For example, type
`getindexinfo`. For the filter check further down, type
`getblockfilter(getbestblockhash())`.

## Before you start — check three things

### 1. You're on DigiByte Core 9.26

```bash
digibyte-cli getnetworkinfo | grep subversion
```
Expect something like `"subversion": "/DigiByte:9.26.7/"`. Upgrade an 8.x
node first: 8.x predates the retirement of Groestl mining at block
23,808,000 and the DigiDollar rules active since block 23,869,440, so it
can accept blocks the rest of the network rejects — not a node a wallet
should sync from.

### 2. You're not running a pruned node

```bash
digibyte-cli getblockchaininfo | grep pruned
```
Must be `"pruned": false`. After a wallet finds a match in a filter it asks for
that block, and a pruned node no longer has the old ones.

### 3. You have room for about 4 GB more disk

The filter index was 3.9 GB in December 2026, at block 24.79 million. It sits
alongside the block data, and both keep growing. Check free space:

- Linux / macOS: `df -h ~/.digibyte` (or wherever your data directory lives)
- Windows: open `%APPDATA%\DigiByte` in File Explorer and check the drive's free space

If you have less than about 15 GB free, make space before continuing.

---

## Linux — systemd service (most common)

### 1. Find your config file

Typically one of:
```
~/.digibyte/digibyte.conf          # if you run as your login user
/root/.digibyte/digibyte.conf      # if you run as root
/home/digibyte/.digibyte/digibyte.conf   # dedicated user
```

### 2. Add the two lines

```bash
sudo nano ~/.digibyte/digibyte.conf
```
(adjust the path for your user). Add these lines, above any line that
starts with `[`:
```
blockfilterindex=basic
peerblockfilters=1
```
Save and exit (Ctrl+X, Y, Enter in nano).

### 3. Restart the daemon

```bash
sudo systemctl restart digibyted
```
If your unit is named differently (`digibyte`, `dgbd`, etc.), use that.

### 4. Watch the index build

```bash
sudo journalctl -u digibyted -f
```
Look for `basic block filter index thread start` and then lines that begin
`Syncing basic block filter index`. Ctrl+C to stop
tailing — the build continues in the background. If nothing appears, the node writes
to its own log instead:
```bash
tail -f ~/.digibyte/debug.log | grep -i 'block filter'
```

To check progress from the RPC:
```bash
digibyte-cli getindexinfo
```
You'll see:
```json
{
  "basic block filter index": {
    "synced": false,
    "best_block_height": 14500000
  }
}
```
`synced: false` with a climbing `best_block_height` means it's working.
Expect 4–12 hours depending on disk speed (SSD ~4h, slow spinning rust
can run all day).

## Linux — running the binary directly (`./digibyted`)

If you don't use systemd and just launch `digibyted` manually:

```bash
# 1. Edit the config (same as above)
nano ~/.digibyte/digibyte.conf

# 2. Stop the running daemon gracefully
digibyte-cli stop

# 3. Wait until it stops answering
while digibyte-cli getblockchaininfo >/dev/null 2>&1; do sleep 2; done

# 4. Start it back up
./digibyted -daemon

#    If it says it cannot lock the data directory, wait a minute and try again.

# 5. Watch the log
tail -f ~/.digibyte/debug.log | grep -i filter
```

---

## Windows

### 1. Find your config file

Open File Explorer and paste this into the address bar:
```
%APPDATA%\DigiByte
```
You'll see `digibyte.conf` there. If it doesn't exist, create it — a
plain text file, no `.txt` extension.

### 2. Add the two lines

Right-click `digibyte.conf` → **Open with** → **Notepad**. Add these
lines, above any line that starts with `[`:
```
blockfilterindex=basic
peerblockfilters=1
```
Save.

### 3. Restart the node

**If you run DigiByte Core as a desktop app (digibyte-qt.exe):**
- File → Exit.
- Wait for the window to fully close (can take 30–60 s as it flushes).
- Relaunch the app from the Start menu.

**If you run `digibyted.exe` as a Windows service:**
- Press `Win+R`, type `services.msc`, Enter.
- Find "DigiByte Core" (or similar), right-click → **Restart**.

### 4. Watch the index build

**Desktop app:** open **Window → Console** and type `getindexinfo`.

**Windows service:** open a Command Prompt and run the tool from the folder where
DigiByte Core is installed, usually:
```cmd
"C:\Program Files\DigiByte\daemon\digibyte-cli.exe" getindexinfo
```
Same meaning as on Linux — `synced: false` with increasing height means
it's working. Re-run every 10 minutes to watch progress.

---

## macOS

Config file at `~/Library/Application Support/DigiByte/digibyte.conf`.
Same two lines.

**Desktop app:** quit DigiByte Core (Cmd+Q), wait for it to close, then open it
again.

**Running headless:**
```bash
digibyte-cli stop
# wait for it to stop, then:
./digibyted -daemon
```

---

## Open port 12024

Phones connect **to** your node, so it must accept connections from outside.

**On a rented server (VPS):** allow TCP 12024 in the server's firewall, and in
your provider's control panel if it has a firewall of its own. On Ubuntu or
Debian with `ufw`:
```bash
sudo ufw allow 12024/tcp
```

**At home, behind a router:**
1. Give the computer a fixed address on your network (often called a "DHCP
   reservation").
2. In the router's settings, forward TCP port 12024 to that address.
3. Allow DigiByte Core through the computer's own firewall (Windows asks the
   first time it runs).

Do **not** open the RPC port. Only 12024 needs to be reachable.

**Test it from outside your own network,** for example from a server or a friend's
computer, with your public address in place of `YOUR.PUBLIC.IP`. (To find that address, search the web for
"what is my IP" from the node's own network.) On Linux or macOS:
```bash
nc -vz YOUR.PUBLIC.IP 12024
```
It should say the connection succeeded. In Windows PowerShell:
```powershell
Test-NetConnection YOUR.PUBLIC.IP -Port 12024
```
`TcpTestSucceeded : True` means the port is open. A test from inside your own network can
fail or succeed wrongly.

**Or ask the node,** a few hours after it started:
```bash
digibyte-cli getnetworkinfo | grep connections_in
```
A number above 0 means others can reach you. If it stays at 0, the port is
probably still closed.

**If your provider shares one public address between customers** (CGNAT, common on
mobile, satellite and some fibre lines), forwarding a port at home cannot work. Ask
the provider for a public address, or run the node on a rented server.

---

## Verify it's working

Once `getindexinfo` shows `synced: true`, run these checks. The port test above is
the fourth:

### 1. Index is ready to serve

```bash
digibyte-cli getindexinfo
```
```json
{
  "basic block filter index": {
    "synced": true,
    "best_block_height": 24792427
  }
}
```

### 2. You can produce a filter for any block

```bash
digibyte-cli getblockfilter $(digibyte-cli getbestblockhash)
```
Expect a JSON blob with `"filter": "<hex string>"` and
`"header": "<hex string>"`. Any error here means the index isn't
actually serving — re-check config.

### 3. You're advertising `NODE_COMPACT_FILTERS` to peers

On the node itself:
```bash
digibyte-cli getnetworkinfo | grep COMPACT_FILTERS
```
It should print `"COMPACT_FILTERS"`. No output means `peerblockfilters=1` is not
in effect.

You can also verify from a second node connected to yours:
```bash
digibyte-cli getpeerinfo | grep -A10 "<your-node-ip>"
```
The `servicesnames` of that entry must include `COMPACT_FILTERS`.

---

## What changes for your node

**Disk:** about 4 GB (3.9 GB at block 24.79 million). Grows slowly
with each new block.

**CPU during initial build:** noticeable for the first 4–12 hours.
Single-threaded. After that, negligible — just updating on each new
block as they arrive.

**Memory:** negligible. A few MB of cache.

**Bandwidth:** slight increase — you'll serve filter data to light
clients that ask. A new cfheaders request is ~65 KB, a new cfilters
request up to ~50 KB. If mobile wallets adopt this, you might see an
extra few MB per day of outbound. Not significant on any broadband
connection.

**Regular block serving:** unaffected. Your node keeps doing everything
it was doing; filter serving is additive.

---

## Troubleshooting

**"Cannot set -peerblockfilters without -blockfilterindex."**
`blockfilterindex=basic` is missing or misspelled. The node does not start until
both lines are there.

**Your node is pruned (`prune=<n>` is set)**
Either remove that line and start the node once with `-reindex` (on the command
line, `digibyted -reindex`, not in `digibyte.conf`), which downloads the whole
chain again, or don't enable filters on this node.

**"Permission denied" opening digibyte.conf**
On Linux, the file is owned by whichever user runs the daemon. Use
`sudo` to edit, or `sudo chown` it to yourself temporarily.

**`getblockfilter` returns "Index is not enabled for filtertype basic"**
`blockfilterindex=basic` is not in effect: check that you edited the config
file this node really uses, and restart it. An error that says filters are
"still in the process of being indexed" only means the build is not finished.

**The node seems to be doing nothing after restart**
Look at the debug log (`~/.digibyte/debug.log` on Linux/macOS,
`%APPDATA%\DigiByte\debug.log` on Windows) — filter build messages
include `basic block filter index`. Tail the log; if you see no activity at
all, the daemon may not have restarted cleanly. `digibyte-cli
getnetworkinfo` will refuse-connect if the daemon is actually down.

**Index build is taking way longer than 12 hours**
On very slow storage (USB drives, network shares) this is normal. SSDs
do it in hours; an external USB 2.0 drive can take a day or two.

---

## Reporting back

Once your node is serving filters and reachable, please tell us at
[github.com/JohnnyLawDGB/digibytewallet-android](https://github.com/JohnnyLawDGB/digibytewallet-android/issues).
We make **HoldFast Wallet**, an Android wallet for DigiByte that uses
BIP 157/158 to sync without giving your addresses to anyone. (It is not the
app called "DigiByte Wallet" in the stores.) Every node that serves filters
gives phones one more independent place to sync from. An issue is public: leave
your node's address out of it if you do not want it published.

Questions / issues with the setup: open an issue at
[github.com/JohnnyLawDGB/digibytewallet-android](https://github.com/JohnnyLawDGB/digibytewallet-android/issues)
or reach out directly to the node operators who shared this guide.

---

## Further reading

- [BIP 157 — Client Side Block Filtering](https://github.com/bitcoin/bips/blob/master/bip-0157.mediawiki)
- [BIP 158 — Compact Block Filters for Light Clients](https://github.com/bitcoin/bips/blob/master/bip-0158.mediawiki)
- [DigiByte Core releases](https://github.com/DigiByte-Core/digibyte/releases)
