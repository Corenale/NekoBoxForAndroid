# NekoBox for Android

[![API](https://img.shields.io/badge/API-23%2B-brightgreen.svg?style=flat)](https://android-arsenal.com/api?level=23)
[![License: GPL-3.0](https://img.shields.io/badge/license-GPL--3.0-orange.svg)](https://www.gnu.org/licenses/gpl-3.0)

## Disclaimer

> This project is intended solely for technical research and code learning purposes and does not provide any form of network proxy service. Please do not use this project for any activities that violate local laws and regulations. Do not use this project in production environments. Users are fully responsible for any risks that may arise from using this project. If you download or reference this project, please delete all related content within 24 hours and avoid long-term storage, distribution, or dissemination of any part of this project. **The author reserves the right to modify, update, or remove any part of this project or its contents at any time without prior notice.**

## Downloads

[4pda](https://4pda.to/forum/index.php?showtopic=1121122)

## Supported Protocols

* SOCKS (4/4a/5)
* HTTP(S)
* SSH
* Shadowsocks
* ShadowsocksR
* VMess
* Trojan
* VLESS
* AnyTLS/AnyReality
* Snell 1/2/3/4/5
* ShadowTLS
* TUIC
* Juicity
* Hysteria 1/2
* WireGuard
* AmneziaWG 2.0
* Trojan-Go (trojan-go-plugin)
* NaïveProxy
* Mieru (mieru-plugin)
* ByeDPI
* MasterDnsVPN

<details>
<summary>XHTTP Extra TLS Configuration Example</summary>

<pre><code class="language-json">
{
	"headers": {
		"User-Agent": "Mozilla/5.0"
	},
	"no_grpc_header": false,
	"x_padding_bytes": "100-10000",
	"sc_max_each_post_bytes": 1000000,
	"sc_min_posts_interval_ms": 30,
	"xmux": {
		"max_concurrency": "16-32",
		"max_connections": "0-0",
		"c_max_reuse_times": "0-0",
		"h_max_request_times": "600-900",
		"h_max_reusable_secs": "1800-3000",
		"h_keep_alive_period": 0
	},
	"x_padding_obfs_mode": false,
	"x_padding_key": "",
	"x_padding_header": "",
	"x_padding_placement": "",
	"x_padding_method": "",
	"uplink_http_method": "",
	"session_placement": "",
	"session_key": "",
	"seq_placement": "",
	"seq_key": "",
	"uplink_data_placement": "",
	"uplink_data_key": "",
	"uplink_chunk_size": 0,
	"download": {
		"mode": "auto",
		"host": "b.yourdomain.com",
		"path": "/xhttp",
		"headers": {
			"User-Agent": "Mozilla/5.0"
		},
		"no_grpc_header": false,
		"x_padding_bytes": "100-10000",
		"sc_max_each_post_bytes": 1000000,
		"sc_min_posts_interval_ms": 30,
		"xmux": {
			"max_concurrency": "16-32",
			"max_connections": "0-0",
			"c_max_reuse_times": "0-0",
			"h_max_request_times": "600-900",
			"h_max_reusable_secs": "1800-3000",
			"h_keep_alive_period": 0
		},
		"x_padding_obfs_mode": false,
		"x_padding_key": "",
		"x_padding_header": "",
		"x_padding_placement": "",
		"x_padding_method": "",
		"uplink_http_method": "",
		"session_placement": "",
		"session_key": "",
		"seq_placement": "",
		"seq_key": "",
		"uplink_data_placement": "",
		"uplink_data_key": "",
		"uplink_chunk_size": 0,
		"server": "$(ip_or_domain_of_your_cdn)",
		"server_port": 443,
		"tls": {
			"enabled": true,
			"server_name": "b.yourdomain.com",
			"alpn": "h2",
			"utls": {
				"enabled": true,
				"fingerprint": "chrome"
			}
		}
	}
}
</code></pre>
</details>

<details>
<summary>XHTTP Extra Reality Configuration Example</summary>

<pre><code class="language-json">
{
	"headers": {
		"User-Agent": "Mozilla/5.0"
	},
	"no_grpc_header": false,
	"x_padding_bytes": "100-10000",
	"sc_max_each_post_bytes": 1000000,
	"sc_min_posts_interval_ms": 30,
	"xmux": {
		"max_concurrency": "16-32",
		"max_connections": "0-0",
		"c_max_reuse_times": "0-0",
		"h_max_request_times": "600-900",
		"h_max_reusable_secs": "1800-3000",
		"h_keep_alive_period": 0
	},
	"x_padding_obfs_mode": false,
	"x_padding_key": "",
	"x_padding_header": "",
	"x_padding_placement": "",
	"x_padding_method": "",
	"uplink_http_method": "",
	"session_placement": "",
	"session_key": "",
	"seq_placement": "",
	"seq_key": "",
	"uplink_data_placement": "",
	"uplink_data_key": "",
	"uplink_chunk_size": 0,
	"download": {
		"mode": "auto",
		"host": "example.com",
		"path": "/xhttp",
		"headers": {
			"User-Agent": "Mozilla/5.0"
		},
		"no_grpc_header": false,
		"x_padding_bytes": "100-10000",
		"sc_max_each_post_bytes": 1000000,
		"sc_min_posts_interval_ms": 30,
		"xmux": {
			"max_concurrency": "16-32",
			"max_connections": "0-0",
			"c_max_reuse_times": "0-0",
			"h_max_request_times": "600-900",
			"h_max_reusable_secs": "1800-3000",
			"h_keep_alive_period": 0
		},
		"x_padding_obfs_mode": false,
		"x_padding_key": "",
		"x_padding_header": "",
		"x_padding_placement": "",
		"x_padding_method": "",
		"uplink_http_method": "",
		"session_placement": "",
		"session_key": "",
		"seq_placement": "",
		"seq_key": "",
		"uplink_data_placement": "",
		"uplink_data_key": "",
		"uplink_chunk_size": 0,
		"server": "$(ip_or_domain_of_your_cdn)",
		"server_port": 443,
		"tls": {
			"enabled": true,
			"server_name": "example.com",
			"reality": {
				"enabled": true,
				"public_key": "$(your_publicKey)",
				"short_id": "$(your_shortId)"
			},
			"utls": {
				"enabled": true,
				"fingerprint": "chrome"
			}
		}
	}
}
</code></pre>
</details>

## Supported Subscription Format

* Some widely used formats (like Shadowsocks, ClashMeta and v2rayN)
* Remnawave (only with Happ / v2RayTun spoof)
* sing-box outbound

Only resolving outbound, i.e. nodes, is supported. Information such as diversion rules are ignored.

## Building

See [BUILDING.md](BUILDING.md) for the pinned NekoBox+ dependency graph,
Android toolchain and unsigned verification commands.

## Credits

Core:

- [SagerNet/sing-box](https://github.com/SagerNet/sing-box)
- [starifly/sing-box](https://github.com/starifly/sing-box)

Android GUI:

- [shadowsocks/shadowsocks-android](https://github.com/shadowsocks/shadowsocks-android)
- [SagerNet/SagerNet](https://github.com/SagerNet/SagerNet)
- [MatsuriDayo/NekoBoxForAndroid](https://github.com/MatsuriDayo/NekoBoxForAndroid)

Web Dashboard:

- [metacubexd](https://github.com/MetaCubeX/metacubexd)
