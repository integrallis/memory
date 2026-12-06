#!/usr/bin/env python3
"""Runs a command in its own process group under a wall-clock limit (the protocol's stop rule).

    cell_limit.py SECONDS LOG -- COMMAND...

The command's output goes to LOG. On overrun the whole process group (Gradle and the JVM it forks)
is killed and the exit status is 124, as coreutils' timeout reports it."""
import os, signal, subprocess, sys

limit = int(sys.argv[1])
log = sys.argv[2]
command = sys.argv[sys.argv.index("--") + 1:]
with open(log, "wb") as out:
    process = subprocess.Popen(command, stdout=out, stderr=subprocess.STDOUT, start_new_session=True)
    try:
        sys.exit(process.wait(timeout=limit))
    except subprocess.TimeoutExpired:
        os.killpg(process.pid, signal.SIGTERM)
        try:
            process.wait(timeout=60)
        except subprocess.TimeoutExpired:
            os.killpg(process.pid, signal.SIGKILL)
            process.wait()
        sys.exit(124)
