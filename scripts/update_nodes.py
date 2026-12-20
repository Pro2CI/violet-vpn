import base64
import concurrent.futures
import json
import os
import socket
import time
import urllib.request
from urllib.parse import urlparse

# Встроенные агрегаторы (используются, если рядом нет sources.txt)
DEFAULT_SOURCES = [
    "https://raw.githubusercontent.com/barry-far/V2ray-Config/main/Sub1.txt",
    "https://raw.githubusercontent.com/barry-far/V2ray-Config/main/Sub2.txt",
    "https://raw.githubusercontent.com/Epodonios/v2ray-configs/main/Splitted-By-Protocol/vless.txt",
    "https://raw.githubusercontent.com/Epodonios/v2ray-configs/main/Splitted-By-Protocol/trojan.txt",
    "https://raw.githubusercontent.com/Epodonios/v2ray-configs/main/Splitted-By-Protocol/ss.txt",
    "https://raw.githubusercontent.com/Epodonios/v2ray-configs/main/Splitted-By-Protocol/vmess.txt",
]

SOURCES_FILE = "sources.txt"
ALLOWED_PREFIXES = ("vless://", "trojan://", "ss://", "vmess://", "hysteria2://", "hy2://")
UDP_PREFIXES = ("hysteria2://", "hy2://")

MAX_NODES_TO_CHECK = 400
MAX_ALIVE_NODES = 40
TIMEOUT_SEC = 1.5
OUTPUT_FILE = "free_nodes.txt"


def load_sources() -> list[str]:
    """Читает список URL-подписок из sources.txt, если файл существует."""
    if os.path.exists(SOURCES_FILE):
        with open(SOURCES_FILE, "r", encoding="utf-8") as f:
            custom = [
                line.strip()
                for line in f
                if line.strip() and not line.strip().startswith("#")
            ]
        if custom:
            return custom
    return DEFAULT_SOURCES


def fetch_source(url: str) -> list[str]:
    """Скачивает список ссылок по URL (поддерживает обычный текст и Base64)."""
    try:
        req = urllib.request.Request(url, headers={"User-Agent": "VioletVPN-Updater/2.0"})
        with urllib.request.urlopen(req, timeout=12) as resp:
            raw = resp.read().decode("utf-8", errors="ignore").strip()
    except Exception:
        return []

    if "://" not in raw:
        try:
            padded = raw + "=" * (-len(raw) % 4)
            raw = base64.b64decode(padded).decode("utf-8", errors="ignore")
        except Exception:
            return []

    return [
        line.strip()
        for line in raw.splitlines()
        if line.strip().startswith(ALLOWED_PREFIXES)
    ]


def extract_host_port(link: str) -> tuple[str | None, int]:
    """Извлекает (host, port) из vless/trojan/ss/vmess/hysteria2 ссылок."""
    if link.startswith("vmess://"):
        b64_part = link[len("vmess://"):].split("#", 1)[0].strip()
        padded = b64_part + "=" * (-len(b64_part) % 4)
        data = json.loads(base64.b64decode(padded).decode("utf-8", errors="ignore"))
        return data.get("add"), int(data.get("port") or 443)

    if link.startswith("ss://"):
        body = link[len("ss://"):].split("#", 1)[0].strip()
        if "@" in body:
            host_part = body.rsplit("@", 1)[1].split("?", 1)[0]
        else:
            padded = body + "=" * (-len(body) % 4)
            decoded = base64.b64decode(padded).decode("utf-8", errors="ignore")
            host_part = decoded.rsplit("@", 1)[1] if "@" in decoded else ""
        if ":" in host_part:
            host, port_str = host_part.rsplit(":", 1)
            return host.strip("[]"), int(port_str or 443)
        return None, 443

    parsed = urlparse(link)
    return parsed.hostname, int(parsed.port or 443)


def check_node(link: str) -> tuple[int, str] | None:
    """Проверяет TCP-доступность сервера. UDP-протоколы (hysteria2/hy2) пропускаются без отсева."""
    try:
        host, port = extract_host_port(link)
        if not host:
            return None

        if link.startswith(UDP_PREFIXES):
            # Hysteria2 работает по UDP/QUIC — проверяем только резолв домена
            socket.getaddrinfo(host, port)
            return (150, link)

        start = time.monotonic()
        with socket.create_connection((host, port), timeout=TIMEOUT_SEC):
            rtt_ms = int((time.monotonic() - start) * 1000)
            return (max(1, rtt_ms), link)
    except Exception:
        return None


def main() -> None:
    sources = load_sources()
    unique_links = []
    seen = set()

    for url in sources:
        for link in fetch_source(url):
            base_key = link.split("#", 1)[0]
            if base_key not in seen:
                seen.add(base_key)
                unique_links.append(link)

    candidates = unique_links[:MAX_NODES_TO_CHECK]
    alive = []

    with concurrent.futures.ThreadPoolExecutor(max_workers=40) as pool:
        for result in pool.map(check_node, candidates):
            if result is not None:
                alive.append(result)

    alive.sort(key=lambda item: item[0])
    top_links = [link for _, link in alive[:MAX_ALIVE_NODES]]

    with open(OUTPUT_FILE, "w", encoding="utf-8") as f:
        f.write("\n".join(top_links) + ("\n" if top_links else ""))

    print(
        f"Источников: {len(sources)} | Проверено: {len(candidates)} | "
        f"Живых: {len(alive)} | Сохранено: {len(top_links)}"
    )


if __name__ == "__main__":
    main()
