"""Read-only USB smoke test. Never log the personal profile or reset the board."""
import argparse
import json
import time
import serial


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("port")
    parser.add_argument("--version")
    args = parser.parse_args()
    link = serial.Serial(port=None, baudrate=115200, timeout=0.4)
    link.port = args.port
    link.dtr = link.rts = False
    link.open()
    with link:
        pending = bytearray()

        def lines(seconds):
            deadline = time.monotonic() + seconds
            while time.monotonic() < deadline:
                end = pending.find(b"\n")
                if end < 0:
                    pending.extend(link.read(max(1, link.in_waiting)))
                    continue
                row = bytes(pending[:end]).rstrip(b"\r")
                del pending[:end + 1]
                if row.startswith(b"@E ") or b"Guru Meditation" in row:
                    raise RuntimeError(row[:48])
                if row.startswith(b"@"):
                    yield row
            raise TimeoutError("No complete reply")

        link.write(b"config\n")
        cfg = json.loads(next(line[3:] for line in lines(6) if line.startswith(b"@C ")))
        print("firmware", cfg["ver"])
        if args.version and cfg["ver"] != args.version:
            raise RuntimeError("Unexpected device version")
        if not cfg.get("journal"):
            raise RuntimeError("Journal verification unsupported")
        for cmd, kind in [(b"bat", b"B"), (b"hist", b"H")]:
            start = time.monotonic()
            link.write(cmd + b" 1729\n")
            header = b"@J " + kind + b" 1729 "
            received = 0
            expected = None
            previous = None
            checksum = 2166136261
            concurrent_config = False
            finished = False
            for line in lines(12):
                if line.startswith(b"@C "):
                    concurrent_config = json.loads(line[3:])["ver"] == cfg["ver"]
                elif line.startswith(header + b"end "):
                    if expected != received or checksum != int(line.split()[-1]):
                        raise ValueError("Incomplete journal")
                    finished = True
                elif line.startswith(header):
                    expected = int(line.split()[-1])
                    link.write(b"config\n")
                elif line.startswith(b"@" + kind + b" "):
                    fields = list(map(int, line.split()[1:]))
                    if len(fields) != (6 if kind == b"B" else 11):
                        raise ValueError("Broken row")
                    if kind == b"B" and previous is not None and fields[0] != (previous + 1) % 2**32:
                        raise ValueError("Sequence gap")
                    previous = fields[0]
                    for char in line + b"\n":
                        checksum = ((checksum ^ char) * 16777619) & 0xffffffff
                    received += 1
                if finished and concurrent_config:
                    print(cmd.decode(), received, "rows, checksum + config OK,", round(time.monotonic() - start, 2), "s")
                    break
        for line in lines(5):
            if line.startswith(b"@S "):
                status = json.loads(line[3:])
                if "maxsave" in cfg:
                    if cfg["maxsave"] not in (0, 1) or status.get("max") != cfg["maxsave"]:
                        raise ValueError("Power mode mismatch")
                    if status.get("level") not in (0, 25, 100):
                        raise ValueError("Invalid display level")
                    print("power OK, maximum", status["max"], "level", status["level"])
                print("status OK, screen", status["scr"])
                break


if __name__ == "__main__":
    main()
