#!/usr/bin/env python3
"""Boots the small Linux in QEMU and talks to it as the Mac program does, with a made-up licence.

usage: test.py <build.sh's out dir>

Checks everything up to where a real licence is needed: the machine boots and gets an address, the
library loads and starts its tunnel, and it turns the made-up licence down.
"""
import base64
import socket
import subprocess
import sys
import time

out = sys.argv[1]
qemu = subprocess.Popen(
    ["qemu-system-aarch64", "-M", "virt,gic-version=3", "-cpu", "max,pauth-impdef=on", "-smp", "2", "-m", "192", "-nographic", "-no-reboot",
     "-kernel", f"{out}/kernel", "-initrd", f"{out}/initrd.gz", "-append", "console=ttyAMA0 ip=dhcp agent.tcp panic=-1",
     "-netdev", "user,id=n,hostfwd=tcp:127.0.0.1:15000-:5000,hostfwd=tcp:127.0.0.1:15001-:5001",
     "-device", "virtio-net-pci,netdev=n"],
    stdin=subprocess.DEVNULL, stdout=open(f"{out}/console.log", "wb"), stderr=subprocess.STDOUT)


def b64(data):
    return base64.b64encode(data).decode() or "-"


def talk():
    start = time.time()
    while True:  # QEMU takes the connection before the machine listens, and then drops it
        if time.time() - start > 60 or qemu.poll() is not None:
            raise SystemExit("the machine did not start")
        try:
            s = socket.create_connection(("127.0.0.1", 15000))
            s.settimeout(30)
            f = s.makefile("rw", newline="\n")
            if f.readline() == "ready\n":
                break
        except OSError:
            pass
        time.sleep(0.2)
    print(f"ready after {time.time() - start:.1f} s")
    for line in (f"time {int(time.time())}", f"module 5 {b64(bytes(range(113)))}", f"password {b64(b'1234')}",
                 "user 1", "client 999 42", "version 7 0 0 1", f"info {b64(b'Acme')} {b64(b'Phone')} {b64(b'15')}",
                 "address 10.2.0.5", "server 127.0.0.1 1 " + b64(b"test"), "connect"):
        f.write(line + "\n")
    f.flush()
    for line in f:
        word, *rest = line.split()
        text = base64.b64decode(rest[-1]).decode() if word in ("log", "failed") else " ".join(rest)
        print(f"  {word}: {text}")
        if word == "failed":
            f.write("quit\n")
            f.flush()
            return text
    raise SystemExit("the machine stopped before it answered")


try:
    text = talk()
    if "licence" not in text and "password" not in text:
        raise SystemExit("this is not the answer a made-up licence should get")
    qemu.wait(20)
    print("switched off cleanly")
finally:
    qemu.kill()
