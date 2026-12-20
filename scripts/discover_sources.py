import base64
import concurrent.futures
import os
import urllib.request

# Открытые каталоги/источники, откуда можно автоматически собирать рабочие подписки
CANDIDATE_SUBSCRIPTIONS = [
    "https://raw.githubusercontent.com/barry-far/V2ray-Config/main/Sub1.txt",
    "https://raw.githubusercontent.com/barry-far/V2ray-Config/main/Sub2.txt",
    "https://raw.githubusercontent.com/barry-far/V2ray-Config/main/Sub3.txt",
    "https://raw.githubusercontent.com/Epodonios/v2ray-configs/main/Splitted-By-Protocol/vless.txt",
    "https://raw.githubusercontent.com/Epodonios/v2ray-configs/main/Splitted-By-Protocol/trojan.txt",
    "https://raw.githubusercontent.com/Epodonios/v2ray-configs/main/Splitted-By-Protocol/ss.txt",
    "https://raw.githubusercontent.com/Epodonios/v2ray-configs/main/Splitted-By-Protocol/vmess.txt",
    "https://raw.githubusercontent.com/Epodonios/v2ray-configs/main/Splitted-By-Protocol/hysteria2.txt",
    "https://raw.githubusercontent.com/mahdibland/V2RayAggregator/master/sub/sub_merge.txt",
    "https://raw.githubusercontent.com/yebekhe/TVC/main/subscriptions/xray/normal/mix",
]

SOURCES_FILE = "sources.txt"
ALLOWED_PREFIXES = ("vless://", "trojan://", "ss://", "vmess://", "hysteria2://", "hy2://")
MIN_VALID_NODES = 5
TIMEOUT_SEC = 10


def load_existing_sources() -> list[str]:
    """Читает уже сохранённые URL из sources.txt."""
    if not os.path.exists(SOURCES_FILE):
        return []
    with open(SOURCES_FILE, "r", encoding="utf-8") as f:
        return [
            line.strip()
            for line in f
            if line.strip() and not line.strip().startswith("#")
        ]


def count_valid_nodes(url: str) -> tuple[str, int]:
    """Проверяет URL подписки и считает количество валидных VPN-ссылок внутри."""
    try:
        req = urllib.request.Request(
            url,
            headers={"User-Agent": "VioletVPN-SourceDiscovery/1.0"},
        )
        with urllib.request.urlopen(req, timeout=TIMEOUT_SEC) as resp:
            if resp.status != 200:
                return url, 0
            raw = resp.read().decode("utf-8", errors="ignore").strip()
    except Exception:
        return url, 0

    if not raw:
        return url, 0

    # Если подписка в Base64 — декодируем
    if "://" not in raw:
        try:
            padded = raw + "=" * (-len(raw) % 4)
            raw = base64.b64decode(padded).decode("utf-8", errors="ignore")
        except Exception:
            return url, 0

    count = sum(
        1
        for line in raw.splitlines()
        if line.strip().startswith(ALLOWED_PREFIXES)
    )
    return url, count


def main() -> None:
    existing = load_existing_sources()
    existing_set = set(existing)

    # Проверяем только те URL, которых ещё нет в sources.txt
    to_check = [url for url in CANDIDATE_SUBSCRIPTIONS if url not in existing_set]
    discovered = []

    if to_check:
        with concurrent.futures.ThreadPoolExecutor(max_workers=10) as pool:
            for url, node_count in pool.map(count_valid_nodes, to_check):
                if node_count >= MIN_VALID_NODES:
                    discovered.append((url, node_count))
                    print(f"[OK] {url} — найдено нод: {node_count}")
                else:
                    print(f"[SKIP] {url} — нод: {node_count}")

    if discovered:
        updated = existing + [url for url, _ in discovered]
        with open(SOURCES_FILE, "w", encoding="utf-8") as f:
            f.write("# Автоматически проверенные подписки Violet VPN\n")
            f.write("\n".join(updated) + "\n")
        print(f"Добавлено новых источников в {SOURCES_FILE}: {len(discovered)}")
    else:
        print(f"Новых рабочих источников не найдено. Всего в {SOURCES_FILE}: {len(existing)}")


if __name__ == "__main__":
    main()
