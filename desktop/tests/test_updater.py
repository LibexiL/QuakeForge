from quakeforge.core.release import is_newer, parse_release


def test_versions():
    assert is_newer("1.0.1", "1.0.0")
    assert is_newer("v1.0.10", "1.0.9")
    assert is_newer("1.0.0", "0.0.57")      # CI dev builds update to the first release
    assert not is_newer("1.0.0", "1.0.0")
    assert not is_newer("0.9.9", "1.0.0")


def test_parse_release():
    doc = {"tag_name": "v1.2.0", "body": "notes", "html_url": "https://x/rel",
           "assets": [{"name": "QuakeForge-1.2.0.apk", "browser_download_url": "https://x/a.apk", "size": 1},
                      {"name": "QuakeForge-Setup-1.2.0.exe", "browser_download_url": "https://x/s.exe",
                       "size": 123, "digest": "sha256:ABCDEF"}]}
    info = parse_release(doc)
    assert info.version == "1.2.0" and info.asset_name == "QuakeForge-Setup-1.2.0.exe"
    assert info.size == 123 and info.sha256 == "abcdef"
    assert parse_release({"tag_name": "v2.0.0", "draft": True}) is None
