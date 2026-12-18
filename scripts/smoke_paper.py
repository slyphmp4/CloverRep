#!/usr/bin/env python3
"""Exercise the distribution on an isolated Paper, Purpur or Fabric/Cardboard server."""
import asyncio
import re
import sys
from pathlib import Path

from vote_clients import exercise

FAILURE = re.compile(
    r"CR_FAILURE=|CloverRep startup stopped|Error occurred while (?:enabling|disabling|loading) CloverRep|"
    r"Could not load.*CloverRep|(?:NoClassDefFound|NoSuchMethod|AbstractMethod|Linkage)Error|"
    r"Could not pass event .* to CloverRep|CloverRep.*(?:generated an exception|Storage operation failed)|"
    r"Exception executing command .*cloverrep|Unhandled exception executing command .*CloverRep", re.I)


async def boot(root, version, backend, restart=False, plugin_version="1.9.0"):
    before = set((root / "plugins/CloverRep/backups").glob("*.yml"))
    server = await asyncio.create_subprocess_exec(
        "java", "-Xms512M", "-Xmx2G", "-jar", "server.jar", "nogui", cwd=root,
        stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.STDOUT, limit=1024 * 1024)
    output = asyncio.Queue()
    seen = []

    async def read_console():
        with (root / f"smoke-{int(restart)}.log").open("wb") as log:
            async for data in server.stdout:
                log.write(data)
                line = data.decode(errors="replace").strip()
                print(line, flush=True)
                seen.append(line)
                output.put_nowait(line)
        output.put_nowait(None)

    async def expect(marker, timeout=30):
        async with asyncio.timeout(timeout):
            while True:
                line = await output.get()
                if line is None or FAILURE.search(line):
                    raise AssertionError((marker, line))
                if marker in line:
                    return

    async def command(text, marker):
        server.stdin.write((text + "\n").encode())
        await server.stdin.drain()
        await expect(marker)

    async def check_online():
        if backend == "mysql":
            await command("cloverrep checkdb", "CR_DB=2,2")
        if (root / "plugins/PlaceholderAPI.jar").exists():
            for player, score in (("CloverOne", -1), ("CloverTwo", 1)):
                await command("papi parse " + player + " CR_PAPI=%cloverrep_reputation_raw%", f"CR_PAPI={score}")

    reader = asyncio.create_task(read_console())
    try:
        await expect(f"Enabling CloverRep v{plugin_version}", 260)
        await expect("Done (", 100)
        await command("cloverrep status", f"CR_BACKEND={backend},true")
        await command("cloverrep reload", "CR_RELOAD_OK")
        if version == "26.4":
            await asyncio.wait_for(exercise(restart, check_online), timeout=80)
        await command("cloverrep backup", "CR_BACKUP=reputation-" + backend + "-")
        backups = set((root / "plugins/CloverRep/backups").glob("*.yml")) - before
        assert len(backups) == 1
        snapshot = backups.pop().read_text()
        assert snapshot.strip()
        if version == "26.4":
            assert "CloverOne" in snapshot and "CloverTwo" in snapshot
            assert "reputation: 1" in snapshot and "reputation: -1" in snapshot
        server.stdin.write(b"stop\n")
        await server.stdin.drain()
        await asyncio.wait_for(reader, 60)
        assert await asyncio.wait_for(server.wait(), 10) == 0
        assert any(f"Disabling CloverRep v{plugin_version}" in line for line in seen)
        assert not [line for line in seen if FAILURE.search(line)]
        print("PASS", version, backend, "restart" if restart else "first boot")
    finally:
        if server.returncode is None:
            server.kill()
        await server.wait()
        await reader


async def main():
    root, version, backend = sys.argv[1:]
    root = Path(root)
    previous = root / "CloverRep-1.8.1.jar"
    settings = [root / "plugins/CloverRep" / name for name in ("config.yml", "messages.yml")]
    originals = [file.read_bytes() for file in settings]
    if previous.is_file():
        # Leave the world and data directory in place. Swap only the verified JARs.
        new = root / "plugins/CloverRep-1.9.0.jar"
        old = root / "plugins" / previous.name
        staged = root / new.name
        new.rename(staged)
        previous.rename(old)
        await boot(root, version, backend, plugin_version="1.8.1")
        old.rename(previous)
        staged.rename(new)
    else:
        await boot(root, version, backend)
    if version == "26.4":
        await boot(root, version, backend, restart=True)
    assert originals == [file.read_bytes() for file in settings], "Changed user configuration"
    if previous.is_file():
        print("PASS 1.8.1 -> 1.9.0 preserved settings, scores and vote history")


if __name__ == "__main__":
    asyncio.run(main())
