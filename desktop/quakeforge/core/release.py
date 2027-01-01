"""Release metadata helpers (no Qt) used by the auto-updater."""
from __future__ import annotations

from dataclasses import dataclass

RELEASES_PAGE = "https://github.com/LibexiL/QuakeForge/releases/latest"


def parse_version(v: str) -> tuple:
    out = []
    for part in v.strip().lstrip("vV").replace("-", ".").replace("+", ".").split("."):
        try:
            out.append(int(part))
        except ValueError:
            out.append(0)
    while len(out) < 3:
        out.append(0)
    return tuple(out)


def is_newer(remote: str, local: str) -> bool:
    return parse_version(remote) > parse_version(local)


@dataclass
class UpdateInfo:
    version: str
    notes: str
    page_url: str
    asset_url: str = ""
    asset_name: str = ""
    size: int = 0
    sha256: str = ""


def parse_release(doc: dict) -> UpdateInfo | None:
    tag = str(doc.get("tag_name") or "").lstrip("vV")
    if not tag or doc.get("draft") or doc.get("prerelease"):
        return None
    info = UpdateInfo(version=tag, notes=str(doc.get("body") or ""),
                      page_url=str(doc.get("html_url") or RELEASES_PAGE))
    for a in doc.get("assets") or []:
        name = str(a.get("name") or "")
        if name.lower().startswith(("quakeforge-setup", "tremortracker-setup")) and name.lower().endswith(".exe"):
            info.asset_url = str(a.get("browser_download_url") or "")
            info.asset_name = name
            info.size = int(a.get("size") or 0)
            dg = str(a.get("digest") or "")
            info.sha256 = dg.split(":", 1)[1].lower() if dg.startswith("sha256:") else ""
    return info
