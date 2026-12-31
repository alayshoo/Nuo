# 05 - Home server (interim host)

Until Nuo moves to the Hetzner box (D2), the server runs on a Windows laptop at home, inside WSL2, reached only through Tailscale (D10).

## Why WSL2 and not Docker

- `nuo-server` is one static binary with no runtime, so a container adds little.
- Docker Desktop on Windows runs its own Linux VM anyway. Running directly in WSL2 is one layer less, and the same systemd unit will move to the Hetzner box unchanged.
- Docker can come later if there are more services to run beside Nuo.

## Shape

```
 Phone (Tailscale app) ──tailnet (WireGuard)──► WSL2 Ubuntu on the laptop
                                                 ├─ tailscaled   (own tailnet node, e.g. "nuo-home")
                                                 └─ nuo-server   (systemd, bound to the tailnet IP only)
```

Tailscale runs **inside** WSL2, so the server gets its own tailnet IP and Windows needs no port forwarding or firewall rules. If Tailscale also runs on Windows itself, that is fine: they are two separate nodes.

## Setup

### 1. Windows

```powershell
wsl --install -d Ubuntu-24.04
```

Keep the laptop awake when plugged in (Settings > System > Power: sleep "Never" on power), and make closing the lid do nothing:

```powershell
powercfg /setacvalueindex SCHEME_CURRENT SUB_BUTTONS LIDACTION 0
powercfg /setactive SCHEME_CURRENT
```

Recommended: turn on BitLocker (or Device Encryption). The vaults are encrypted anyway, but it also covers the WSL disk image, logs and the OpenRouter key file.

### 2. Enable systemd in WSL

In Ubuntu, `/etc/wsl.conf`:

```ini
[boot]
systemd=true
```

Then `wsl --shutdown` from Windows and open Ubuntu again.

### 3. Keep WSL running

WSL can stop a distro when no Windows-side session is open, which would stop Nuo. To keep it up, create a Task Scheduler task:

- Trigger: **At startup**
- Action: `wsl.exe -d Ubuntu-24.04 --exec /bin/sleep infinity`
- "Run whether user is logged on or not"

Check it after a reboot: `wsl -l -v` should show the distro as Running without opening a terminal, and `/healthz` should answer from the phone.

### 4. Tailscale (inside Ubuntu)

```sh
curl -fsSL https://tailscale.com/install.sh | sh
sudo tailscale up --hostname nuo-home
tailscale ip -4          # the address to put in nuo.toml as bind
```

In the Tailscale admin console, consider turning off key expiry for this node so it doesn't drop off the tailnet after the default expiry period.

### 5. Build and install

```sh
sudo apt install -y build-essential perl git
curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh
git clone <repo> && cd Nuo/server
cargo build --release
sudo install -m 0755 target/release/nuo-server /usr/local/bin/
```

Alternatively, download the binary from the newest "Nuo server" [release](https://github.com/alayshoo/nuo/releases) and install it under the same name, `/usr/local/bin/nuo-server`. It's built on Ubuntu 24.04 and needs that or newer.

```sh
sudo useradd --system --home /var/lib/nuo --shell /usr/sbin/nologin nuo
sudo install -d -o nuo -g nuo -m 0700 /var/lib/nuo
sudo install -d -m 0755 /etc/nuo
sudo install -m 0644 nuo.example.toml /etc/nuo/nuo.toml   # then set bind to the tailnet IP
```

The OpenRouter API key and the models are set from the app (Settings), not on the server: they're stored in the encrypted `settings` vault. Chat stays off until the app has set a key and a chat model.

For the agent's Python tool, install bubblewrap and the venv with the approved libraries (`server/python/requirements.txt`):

```sh
sudo apt install -y bubblewrap python3-venv
sudo python3 -m venv /opt/nuo/python
sudo /opt/nuo/python/bin/pip install -r python/requirements.txt
```

At startup the server runs a test script in the sandbox and logs `agent ready ... tools=["run_python"]`, or `run_python disabled: <reason>` if it can't. If the reason mentions permissions or the uid map, Ubuntu's AppArmor is blocking unprivileged user namespaces (WSL2 usually doesn't enforce it). Allow them with:

```sh
echo 'kernel.apparmor_restrict_unprivileged_userns=0' | sudo tee /etc/sysctl.d/60-nuo-userns.conf
sudo sysctl --system
```

### 6. systemd unit

`/etc/systemd/system/nuo.service`:

```ini
[Unit]
Description=Nuo server
After=network-online.target tailscaled.service
Wants=network-online.target tailscaled.service

[Service]
User=nuo
Group=nuo
Environment=NUO_CONFIG=/etc/nuo/nuo.toml
ExecStart=/usr/local/bin/nuo-server serve
# The tailnet IP may not be up yet at boot; retry until bind succeeds.
Restart=on-failure
RestartSec=5

# Hardening: no core dumps of keys in RAM, minimal filesystem access.
LimitCORE=0
NoNewPrivileges=true
ProtectSystem=strict
ProtectHome=true
ReadWritePaths=/var/lib/nuo
PrivateTmp=true
PrivateDevices=true
ProtectKernelTunables=true
ProtectControlGroups=true
RestrictSUIDSGID=true
UMask=0077
# A hard ceiling for the server and every Python sandbox together (the
# sandbox's memory limit is per process). If it's hit, the kernel kills a
# sandbox first (oom_score_adj 1000); continue keeps the server running.
MemoryMax=4G
OOMPolicy=continue
TasksMax=512
# Don't add RestrictNamespaces= or PrivateUsers=: the Python sandbox
# (bubblewrap) needs to create user namespaces.

[Install]
WantedBy=multi-user.target
```

```sh
sudo systemctl daemon-reload
sudo systemctl enable --now nuo
journalctl -u nuo -f
```

**Updates, by themselves (recommended).** Every new version of the server on `main` is published as a release, `server-<version>`. To install them at boot and twice a day:

```sh
sudo install -m 0644 systemd/nuo-update.service systemd/nuo-update.timer /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now nuo-update.timer
sudo systemctl start nuo-update            # the first time, to see it work
journalctl -u nuo-update
```

- It takes only a higher version, signed with the key the phone's app is signed with. It runs the new binary first, against your config, and leaves the old one in place if that fails.
- The running server sees the new file and moves over to it once no turn is running and no device has asked for anything for 20 seconds. It's away for a second or two, and **the vaults stay open**: it hands their keys to the new version in memory (doc 02). Were that to fail, it comes back locked, as after a reboot, until you open the app.
- It does the same for a binary you install by hand, so `systemctl restart nuo`, which locks the vaults, isn't needed.
- The app shows the server's version in Settings, Server.
- The version before is kept as `nuo-server.previous`. To go back to it, stop the timer first, or it updates again. A vault a newer version has changed can't be opened by an older one, which then says so. Before 0.6.0 there was no post-quantum encryption: see Upgrades below before going back that far.

```sh
sudo systemctl disable --now nuo-update.timer
sudo cp /usr/local/bin/nuo-server.previous /usr/local/bin/.nuo-server && sudo mv /usr/local/bin/.nuo-server /usr/local/bin/nuo-server
sudo systemctl restart nuo
```

**Public holidays, kept current (optional).** The server has a table of every country's holidays built in. To refresh it at every boot and once a week, from the newest [`holidays`](https://github.com/vacanza/holidays) package:

```sh
sudo apt install -y python3-venv
sudo useradd --system --no-create-home --shell /usr/sbin/nologin nuo-holidays
sudo install -D -m 0644 ../tools/gen_holidays.py /usr/local/lib/nuo/gen_holidays.py
sudo install -m 0644 systemd/nuo-holidays.service systemd/nuo-holidays.timer /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now nuo-holidays.timer
sudo systemctl start nuo-holidays          # the first time, to see it work
journalctl -u nuo-holidays
```

If that failed, fix the cause and use `sudo systemctl stop nuo-holidays` before starting it again; otherwise the start waits for the next automatic try, up to 5 minutes away.

This takes new versions of third-party code from PyPI unattended, so it runs as its own user, with the vaults, Nuo's config and the Windows drives out of its reach. To check that on this machine:

```sh
sudo systemd-run --pipe --wait -p User=nuo-holidays -p TemporaryFileSystem=/mnt:ro -p BindReadOnlyPaths=-/mnt/wsl -p 'InaccessiblePaths=-/var/lib/nuo -/run/WSL -/init' ls -la /mnt   # no c
```

The server only reads the table it writes, checks it line by line, and falls back to the built-in one. PyPI sees the server's IP address, not which countries are shown. Calendars pick a new table up within the hour while the vaults are unlocked.

**Parcel tracking (optional).** Nuo asks where parcels are of [Universal Parcel Scraper](https://github.com/plhery/universal-parcel-scraper), a free service that runs beside it and reads the carriers' own tracking sites. Its licence allows personal, noncommercial use; none of its code is in Nuo. Without it everything else works, and a note with a parcel says the lookup isn't running. It needs Node 24, kept in a folder of its own:

```sh
cd /tmp
curl -fsSLO https://nodejs.org/dist/latest-v24.x/SHASUMS256.txt
f=$(grep -o 'node-v24.*-linux-x64.tar.xz' SHASUMS256.txt)
curl -fsSLO "https://nodejs.org/dist/latest-v24.x/$f"
grep "$f" SHASUMS256.txt | sha256sum -c -
sudo mkdir -p /opt/nuo-node /opt/nuo-parcels
sudo tar -xJf "$f" -C /opt/nuo-node --strip-components=1
cd -
sudo env PATH=/opt/nuo-node/bin:$PATH npm install --prefix /opt/nuo-parcels --ignore-scripts universal-parcel-scraper
sudo install -m 0644 systemd/nuo-parcels.service /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now nuo-parcels
curl http://127.0.0.1:8741/health          # {"ok":true}
```

Then try a number of yours; the first look can take up to a minute:

```sh
curl http://127.0.0.1:8741/v1/track -H 'Content-Type: application/json' -d '{"number": "YOUR NUMBER"}'
```

Carriers change their sites, so when one stops answering, update the service: run the `npm install` line again with `universal-parcel-scraper@latest`, then `sudo systemctl restart nuo-parcels`. Some carriers answer only a real browser, which this setup leaves out; the service's own [README](https://github.com/plhery/universal-parcel-scraper#readme) says how to give it one.

It listens on this machine only, on port 8741 (`[parcels] url` in `nuo.toml` if you move it), as a user of its own that can't reach the vaults. Carriers see the server's IP address and the tracking number (doc 02).

### 7. Set up from the app, right away

In the app, enter the server's address (`http://nuo-home:8740`) and choose the passphrase. The app derives the master key, sets up the vaults (`POST /v1/setup`) and is paired in one step. Do this as soon as the service runs: until then, any device on your tailnet could claim the server.

The passphrase unlocks everything and is the only way back into the data, so pick four or five random words and keep a copy somewhere safe (doc 02). A new phone pairs with the same passphrase, which cuts the old one off.

To check the server from another tailnet device:

```sh
curl http://nuo-home:8740/healthz
```

### 8. Import from Strata

Export an encrypted backup from Strata's Setup screen and copy it to the laptop where the `nuo` user can read it. Then, with the server set up (running or not):

```sh
sudo install -o nuo -m 0600 strata-backup.bin /var/lib/nuo/
sudo -u nuo NUO_CONFIG=/etc/nuo/nuo.toml nuo-server import-strata /var/lib/nuo/strata-backup.bin
sudo rm /var/lib/nuo/strata-backup.bin
```

It asks for the Nuo passphrase (it opens the finance vault itself) and the backup's passphrase. Details in `server/README.md`.

## Operational notes

- **Upgrading from a build where the server held the API key:** remove `api_key_env` and `[agent] model`/`title_model` from `/etc/nuo/nuo.toml` (the server refuses to start with them), delete `/etc/nuo/env` and the unit's `EnvironmentFile=` line, run `sudo systemctl daemon-reload && sudo systemctl restart nuo`, then set the key and models from the app.
- **Reboots lock the vaults.** Windows Update restarts, power loss and `wsl --shutdown` all drop the keys from RAM (D4). Routines stop until you unlock again from the phone. Set Windows Update active hours so restarts happen at a predictable time.
- **Traffic is encrypted twice.** Tailscale's WireGuard outside, the server's own post-quantum TLS inside (doc 02, "In-flight encryption"). There is no certificate to get or renew: the server makes its key, `/var/lib/nuo/tls_key.der`, on first start.
- **Upgrading from a build before post-quantum encryption:** update the server first, then each app, in any order and whenever you like. Addresses, pairings and `nuo.toml` stay as they are: the same port answers old apps in plain HTTP and new ones encrypted, and each app switches by itself the next time it's opened. Settings then says "Post-quantum" on the phone (Server) and on the computer. Once all of them do, add `plain_http = false` at the top of `/etc/nuo/nuo.toml` and restart, so nothing else is taken. Leave it on if you reach the server through your own https proxy (`tailscale serve`, say), as that speaks plain HTTP to it; a proxy at an `http://` address has to drop the `nuo-secure` header, or the apps try to encrypt to the proxy. Don't go back to an older server build afterwards: updated apps can't connect to it or pair with it. If you have to, don't forget the server or unpair in the meantime, which deletes changes not sent yet; updating the server again brings everything back.
- **Backups:** until the backup flow exists (phase 2), the vault files in `/var/lib/nuo/vaults` are safe to copy while the vault is locked; they are useless without the keys. Copy `device_token.sha256`, `computers.json` and `tls_key.der` from `/var/lib/nuo` too: without them the phone and the computers have to be paired again (without `tls_key.der`, they refuse the server as another one), and what a device hadn't sent yet can go with that (always on a computer; on the phone, when it has to forget the server first). Backups from before post-quantum encryption don't have `tls_key.der`: add it right after upgrading.
- **Moving to Hetzner later:** same binary, same unit file, same Tailscale setup; copy `/var/lib/nuo`.
