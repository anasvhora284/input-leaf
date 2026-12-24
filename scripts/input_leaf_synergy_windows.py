#!/usr/bin/env python3
"""Register an Input Leaf client or inspect its Synergy 3.7 connection (Windows).

Registration requires a stopped service to apply; --status reads the running
service. Dry-run by default. Never reads or copies certificate private keys, and never
prints the settings database (which also contains the Synergy license).

Settings live in C:\\ProgramData\\Synergy\\config, which is owned by the Synergy service,
so --apply must be run from an elevated (Administrator) terminal.

Windows port of the macOS helper contributed by @joihn in
https://github.com/anasvhora284/input-leaf/pull/53.
"""
import argparse
import copy
import csv
import ctypes
import hashlib
import io
import ipaddress
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import time
from urllib.request import urlopen


SETTINGS_URL = "http://127.0.0.1:24803/v1/settings"
DEFAULT_CONFIG_DIR = Path(os.environ.get("ProgramData", r"C:\ProgramData")) / "Synergy" / "config"
# Hide the console window flash when spawning helpers from a GUI-less context.
NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0)


def fingerprint(value):
    value = re.sub(r"[:\s]", "", value).lower()
    if not re.fullmatch(r"[0-9a-f]{64}", value):
        raise ValueError("Provide the complete SHA-256 fingerprint from Input Leaf Settings.")
    return value


def core_name(computer):
    name = re.sub(r"[^a-zA-Z0-9]", "", computer["name"]).lower()
    suffix = computer["id"][-8:]
    return f"{name}-{suffix}" if name else suffix


def usable_ipv4(value):
    try:
        address = ipaddress.IPv4Address(value)
    except ipaddress.AddressValueError:
        return False
    return not (
        address.is_loopback or address.is_link_local or address.is_unspecified
        or address.is_multicast or address.is_reserved
    )


# Physical adapters only: excludes VPN/tunnel adapters (WireGuard, Tailscale, OpenVPN TAP),
# Hyper-V/WSL vEthernet switches and loopback. Output is JSON, so it is not affected by
# the Windows display language (unlike parsing ipconfig).
PS_LAN_QUERY = (
    "Get-NetAdapter -Physical | Where-Object Status -eq 'Up' | ForEach-Object { "
    "$a = $_; Get-NetIPAddress -InterfaceIndex $a.ifIndex -AddressFamily IPv4 "
    "-ErrorAction SilentlyContinue | ForEach-Object { "
    "[pscustomobject]@{ Interface = $a.Name; Address = $_.IPAddress } } } "
    "| ConvertTo-Json -Compress"
)


def lan_addresses_from_json(output):
    """Collect usable IPv4 addresses from the PowerShell adapter query."""
    output = output.strip()
    if not output:
        return []
    rows = json.loads(output)
    if isinstance(rows, dict):  # ConvertTo-Json emits a bare object for a single result
        rows = [rows]
    addresses = []
    for row in rows:
        candidate = (str(row.get("Interface", "")), str(row.get("Address", "")))
        if usable_ipv4(candidate[1]) and candidate not in addresses:
            addresses.append(candidate)
    return addresses


def detect_lan_addresses():
    try:
        result = subprocess.run(
            ["powershell.exe", "-NoProfile", "-NonInteractive", "-Command", PS_LAN_QUERY],
            check=True, capture_output=True, text=True, timeout=15, creationflags=NO_WINDOW,
        )
        return lan_addresses_from_json(result.stdout)
    except (OSError, subprocess.SubprocessError, ValueError):
        return []


def show_pc_settings(settings):
    computers = settings.get("computers", [])
    own = next((c for c in computers if c["id"] == settings.get("myId")), None)
    primary = next((c for c in computers if c["id"] == settings.get("mainID", {}).get("id")), None)
    print()
    print(f"This PC: {own['name']}" if own else "This PC:")
    addresses = detect_lan_addresses()
    if addresses:
        print("LAN IPv4 address hints for this PC:")
        for interface, address in addresses:
            print(f"    {address} ({interface})")
        print("Use the address on the same network as the phone; reachability is not tested.")
    else:
        print("LAN IP not detected. Run 'ipconfig', or check Settings > Network & internet > "
              "Wi-Fi/Ethernet > (your network) > IPv4 address.")
    if own and primary and own["id"] != primary["id"]:
        print(f"This PC is SECONDARY. Connect Input Leaf to the current primary, {primary['name']}, instead.")
        primary_ip = settings.get("local_computers", {}).get(primary["id"])
        if isinstance(primary_ip, str) and usable_ipv4(primary_ip):
            print(f"Current primary's last-known LAN IP: {primary_ip} (verify on that computer).")
    else:
        print("When this PC is primary, use its LAN IP in Input Leaf > Add Server (port 24800 is automatic).")
        print("If the phone cannot connect, make sure the network is set to Private and Windows "
              "Defender Firewall allows Synergy inbound on TCP 24800.")
    own_fp = own.get("misc", {}).get("tlsFingerprint") if own else None
    try:
        normalized = fingerprint(own_fp) if isinstance(own_fp, str) else None
    except ValueError:
        normalized = None
    if normalized:
        print("This PC's server certificate SHA-256:")
        print("    " + ":".join(normalized[i:i+2].upper() for i in range(0, 64, 2)))
        print("Compare this fingerprint only when connecting to THIS PC.")
    else:
        print("This PC's server fingerprint is not available in the settings.")
    print("Find it in Synergy Settings > Security (under Advanced) > This computer > Fingerprint.")
    print("Compare all 64 hex digits with Input Leaf's Trust This Server dialog; ignore spaces, colons and case.")


def show_phone_settings(name, screen, settings):
    print()
    print(f"Synergy display name: {name}")
    print("On Android, open Input Leaf > Settings > Screen name and enter exactly:")
    print(f"    {screen}")
    print("The Synergy display name and Input Leaf screen name are different.")
    print("Input Leaf > Settings > Connection security: TLS only (Auto also works).")
    show_pc_settings(settings)


def show_status(settings, name):
    """Report live core status, never the persisted misc.connected placeholder."""
    matches = [
        c for c in settings["computers"]
        if c["name"] == name and not c.get("isRemoved")
    ]
    if len(matches) != 1:
        raise ValueError("Expected one registered phone with that display name; check --name.")
    phone = matches[0]
    status = settings.get("screenStatus", {}).get(phone["id"], {})
    core = status.get("core", "unknown")
    labels = {"connected": "CONNECTED", "disconnected": "DISCONNECTED", "unknown": "UNKNOWN"}
    print(f"Keyboard/mouse connection: {labels.get(core, 'UNKNOWN')}")
    reachable = status.get("serviceReachable")
    if reachable is True:
        service_label = "connected"
    elif reachable is False:
        service_label = "not connected (expected for Input Leaf)"
    else:
        service_label = "unknown"
    print(f"Synergy desktop management link: {service_label}")
    if core == "connected" and reachable is False:
        print("Keyboard/mouse sharing is connected. The missing desktop management link only explains the gray Synergy tile; no action is needed for input sharing.")
    elif core == "unknown" or core not in labels:
        print("Run this command on the primary PC to see the input connection status.")
    show_phone_settings(phone["name"], core_name(phone), settings)


def read_live_settings():
    with urlopen(SETTINGS_URL, timeout=5) as response:
        return json.load(response)["data"]


def overlaps(a, b):
    return (
        a["left"] < b["left"] + b["width"]
        and b["left"] < a["left"] + a["width"]
        and a["top"] < b["top"] + b["height"]
        and b["top"] < a["top"] + a["height"]
    )


def prepare(database, local, name, client_fingerprint, side="below"):
    """Return updated copies; preserve unrelated computers, trust, and options."""
    if database.get("version", {}).get("schemaVersion") != 17 or local.get("version") != 8:
        raise ValueError("Unsupported Synergy settings schema; this helper targets Synergy 3.7 (17/8).")
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9 _.-]{0,47}", name):
        raise ValueError("Name must be 1-48 ASCII letters, digits, spaces, dots, underscores or hyphens.")
    client_fingerprint = fingerprint(client_fingerprint)
    updated, updated_local = copy.deepcopy(database), copy.deepcopy(local)
    data = updated["data"]
    if data.get("override", {}).get("shouldOverride"):
        raise ValueError("Custom config is enabled; this helper cannot modify custom configurations.")
    if not data.get("security", {}).get("encryption"):
        raise ValueError("Enable TLS encryption in Synergy before using this helper.")
    primary_id = data["mainID"]["id"]
    if primary_id != local["myId"]:
        raise ValueError("Run this helper on the primary PC (choose it as primary in Synergy first).")
    computers = data["computers"]
    primary = next(c for c in computers if c["id"] == primary_id and not c.get("isRemoved"))
    # Stable across certificate regeneration. Never reuse an existing desktop identity.
    client_id = hashlib.sha256(("input-leaf:synergy3:" + name).encode()).hexdigest()
    existing = next((c for c in computers if c["id"] == client_id), None)
    if any(c["name"] == name and c["id"] != client_id for c in computers):
        raise ValueError("That display name already belongs to another computer.")
    if existing is None or existing.get("isRemoved"):
        bounds = primary["misc"]
        position = {key: bounds[key] for key in ("left", "top", "width", "height")}
        if side == "below":
            position["top"] += bounds["height"] + 1
        elif side == "above":
            position["top"] -= position["height"] + 1
        elif side == "right":
            position["left"] += bounds["width"] + 1
        elif side == "left":
            position["left"] -= position["width"] + 1
        else:
            raise ValueError("Unknown side")
        if any(
            overlaps(position, c["misc"]) for c in computers
            if not c.get("isRemoved") and c["id"] != client_id
        ):
            raise ValueError("That position is occupied. Choose another --side or move screens in Synergy.")
        phone = {
            "id": client_id, "name": name, "hostname": name, "isRemoved": False,
            "dead_corners": {corner: "" for corner in ("top-left", "top-right", "bottom-left", "bottom-right")},
            "scroll_sensitivity": 0.5,
            "fix": {key: False for key in ("num_lock", "xtest", "capslock", "scr_lock", "sync_language", "invert_scroll", "prevent_sleep")},
            "hdk": {key: False for key in ("caps", "scr_lock", "num_lock")},
            "modifier": {key: key for key in ("Alt", "Meta", "Shift", "Super", "Ctrl")},
            # Synergy's layout editor understands Linux, not Android, as an OS label.
            "misc": {**position, "os": "linux", "connected": False, "logo": "", "customImage": None,
                     "screenCount": 1, "screens": {}, "tlsFingerprint": client_fingerprint},
        }
        if existing is not None:
            computers.remove(existing)
        computers.append(phone)
    else:
        phone = existing
        phone["misc"]["tlsFingerprint"] = client_fingerprint
    peers = updated_local["local_security"].setdefault("trusted_peers", [])
    if any(p["fingerprint"] == client_fingerprint and p["computerId"] != client_id for p in peers):
        raise ValueError("This fingerprint already belongs to a different computer; use the phone's own certificate.")
    matching = [p for p in peers if p["computerId"] == client_id]
    if len(matching) != 1 or matching[0]["fingerprint"] != client_fingerprint:
        peers[:] = [p for p in peers if p["computerId"] != client_id]
        peers.append({
            "fingerprint": client_fingerprint,
            "computerId": client_id,
            "name": name,
            "trustedAt": int(time.time() * 1000),
        })
    if data != database["data"]:
        updated["version"]["syncVersion"] = max(int(time.time() * 1000), database["version"]["syncVersion"] + 1)
    return updated, updated_local, core_name(phone)


def is_admin():
    try:
        return bool(ctypes.windll.shell32.IsUserAnAdmin())
    except (AttributeError, OSError):
        return False


def running_synergy_processes():
    # tasklist shows image names of all sessions (including SYSTEM services) without elevation.
    result = subprocess.run(
        ["tasklist", "/FO", "CSV", "/NH"],
        check=True, capture_output=True, text=True, timeout=10, creationflags=NO_WINDOW,
    )
    names = {row[0].lower() for row in csv.reader(io.StringIO(result.stdout)) if row}
    return sorted(n for n in names if n.startswith("synergy") and n.endswith(".exe"))


def require_stopped():
    # Pausing the core is insufficient: a running service can overwrite both files.
    running = running_synergy_processes()
    if running:
        raise ValueError(
            "Quit Synergy (tray icon > Quit) and stop its Windows service in services.msc "
            "before --apply; pausing sharing is insufficient. Still running: " + ", ".join(running)
        )


def replace_with_retry(source, target, attempts=10):
    # Defender or the search indexer can hold a brief handle on a freshly written file,
    # which makes MoveFileEx fail with a sharing violation. Retry for ~2 seconds.
    for attempt in range(attempts):
        try:
            os.replace(source, target)
            return
        except PermissionError:
            if attempt == attempts - 1:
                raise
            time.sleep(0.2)


def atomic_write(path, contents):
    fd, temporary = tempfile.mkstemp(prefix=".input-leaf-", dir=path.parent)
    try:
        with os.fdopen(fd, "wb") as output:
            output.write(contents)
            output.flush()
            os.fsync(output.fileno())
        replace_with_retry(temporary, path)
    finally:
        if os.path.exists(temporary):
            os.unlink(temporary)


def apply_changes(directory, originals, updates):
    require_stopped()
    if not is_admin():
        raise ValueError("Writing Synergy settings needs an elevated terminal: right-click "
                         "Terminal/PowerShell > Run as administrator, then rerun with --apply.")
    for name, original in originals.items():
        if (directory / name).read_bytes() != original:
            raise ValueError("Settings changed since the preview was read. Run the command again.")
    backup = Path(tempfile.mkdtemp(prefix="input-leaf-backup-", dir=directory))
    for name, original in originals.items():
        atomic_write(backup / name, original)
    try:
        for name, value in updates.items():
            atomic_write(directory / name, (json.dumps(value, indent=2) + "\n").encode())
    except BaseException:
        for name, original in originals.items():
            atomic_write(directory / name, original)
        raise
    return backup


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config-dir", type=Path, default=DEFAULT_CONFIG_DIR)
    parser.add_argument("--name", default="android-phone", help="Display name for the phone in Synergy")
    parser.add_argument("--fingerprint", help="Full SHA-256 fingerprint shown by Input Leaf; required for registration")
    parser.add_argument("--side", choices=("below", "above", "left", "right"), default="below")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--apply", action="store_true", help="Write backed-up settings; requires a stopped Synergy service and an elevated terminal")
    mode.add_argument("--status", action="store_true", help="Show live input status and the exact screen name from the running local Synergy service")
    args = parser.parse_args()
    if not args.status and not args.fingerprint:
        parser.error("--fingerprint is required for registration (or use --status to inspect an existing phone)")
    try:
        if args.status:
            try:
                settings = read_live_settings()
            except (OSError, ValueError, KeyError) as error:
                raise ValueError("Cannot read the local Synergy service. Start Synergy on the primary PC and retry.") from error
            show_status(settings, args.name)
            return
        originals = {name: (args.config_dir / name).read_bytes() for name in ("db.json", "local.json")}
        database, local = (json.loads(originals[name]) for name in ("db.json", "local.json"))
        updated, updated_local, screen = prepare(database, local, args.name, args.fingerprint, args.side)
        print(f"Phone SHA-256: {fingerprint(args.fingerprint)}")
        if updated == database and updated_local == local:
            print("Already registered; no changes needed.")
        elif args.apply:
            backup = apply_changes(args.config_dir, originals, {"db.json": updated, "local.json": updated_local})
            print(f"Saved. Backup: {backup}")
            print("Start the Synergy service and app, then complete the phone settings below.")
        else:
            print("Preview only. After verifying the phone fingerprint, stop Synergy's service and "
                  "rerun with --apply from an elevated terminal.")
        show_phone_settings(args.name, screen, {**database["data"], "myId": local["myId"]})
    except PermissionError as error:
        action = "read status" if args.status else "register phone"
        parser.exit(1, f"Cannot {action}: access denied ({error.filename}). "
                       "Run from an elevated (Administrator) terminal.\n")
    except (OSError, ValueError, KeyError, StopIteration, subprocess.SubprocessError) as error:
        action = "read status" if args.status else "register phone"
        parser.exit(1, f"Cannot {action}: {error}\n")


if __name__ == "__main__":
    main()
