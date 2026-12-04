# nuo-server

The Nuo backend: HTTP API, encrypted vaults and the LLM gateway in one Rust process. Design in [`../docs`](../docs); running it on the home laptop in [`../docs/05-home-server.md`](../docs/05-home-server.md).

## Layout

| Module | What it does |
|---|---|
| `api` | HTTP routes (axum). Everything but `/healthz` needs the device token |
| `auth` | Device pairing: one random token per phone, only its SHA-256 stored |
| `vault` | One SQLCipher database per domain (`finance`, `health`), keys held in RAM only, schema migrations |
| `gateway` | The only code that calls OpenRouter; forces `zdr: true` and `data_collection: "deny"` on every request |
| `hardening` | Marks the process non-dumpable so vault keys don't end up in core dumps |
| `config` | TOML config (`nuo.example.toml`); no secrets in it |

## Develop

```sh
cargo test                 # unit + API tests, no network needed
cargo clippy --all-targets -- -D warnings
cp nuo.example.toml nuo.toml   # set bind = "127.0.0.1:8740", data_dir = "./data"
cargo run -- pair          # prints a device token
cargo run -- serve
```

The first build compiles SQLCipher and OpenSSL from source (needs a C compiler, `make` and `perl`), so it takes a few minutes.

## API (v1, so far)

All calls except `/healthz` need `Authorization: Bearer <device token>`. Errors are `{"error": "<code>"}`.

| Method | Path | Body | Result |
|---|---|---|---|
| GET | `/healthz` | | `ok` |
| GET | `/v1/status` | | each vault's state (`absent`, `locked`, `unlocked`) and whether the LLM gateway has a key |
| POST | `/v1/vaults/{domain}/unlock` | `{"key": "<32 bytes, base64>", "create": false}` | 204; `vault_not_found` 404, `vault_exists` 409, `wrong_key` 403, `bad_key` 400 |
| POST | `/v1/vaults/{domain}/lock` | | 204 |

`create: true` is needed to make a new vault, so a mistake never starts an empty one silently.

Try it:

```sh
T=<device token>
K=$(head -c32 /dev/urandom | base64)   # in the app this comes from the master secret
curl -H "Authorization: Bearer $T" -H 'content-type: application/json' \
     -d "{\"key\":\"$K\",\"create\":true}" http://127.0.0.1:8740/v1/vaults/finance/unlock
curl -H "Authorization: Bearer $T" http://127.0.0.1:8740/v1/status
```
