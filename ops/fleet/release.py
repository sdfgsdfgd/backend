"""Capture the approved backend services from an incumbent and materialize them on an enrolled Ubuntu host."""

import argparse
import contextlib
import fcntl
import json
import os
from pathlib import Path
import pwd
import re
import shlex
import shutil
import sqlite3
import subprocess
import tarfile
import tempfile
import time

import python_runtime
from python_runtime import checksum
from role import BASE, RUN, STATE, atomic, configure, ctl

REPOS = [
    "Desktop/kotlin/backend",
    "Desktop/py/server_py",
    "Desktop/py/arcana",
    "Desktop/py/tradebot",
    "Desktop/cv",
    "Desktop/js/leospecial",
    "Desktop/FE/frontend-next",
]
SYSTEM_FILES = [
    "etc/grafana/grafana.ini",
    "etc/grafana/provisioning",
    "etc/loki/config.yml",
    "etc/promtail/config.yml",
    "etc/nftables.d/tradebot-ib-loopback-firewall.nft",
    "etc/prometheus/prometheus.yml",
    "etc/prometheus/process-exporter.yml",
    "etc/prometheus/device-backups.rules.yml",
    "etc/q-reachability.env",
    "etc/default/grafana-server",
    "etc/default/prometheus",
    "etc/default/prometheus-node-exporter",
    "etc/default/prometheus-process-exporter",
    "usr/local/bin/node_dir_usage.sh",
    "usr/local/bin/node_reachability.sh",
]
MONITOR_STORAGE = (
    ("loki", "/var/lib/loki", "-w"),
    ("promtail", "/var/lib/promtail", "-w"),
    ("prometheus", "/var/lib/node_exporter/textfile_collector", "-r"),
)


def run(cmd, **kw):
    return subprocess.run(cmd, check=True, **kw)


def monitoring():
    parent = Path("/var/lib/node_exporter")
    if not parent.is_dir():
        run(["install", "-d", "-m0755", str(parent)])
    for owner, path, access in MONITOR_STORAGE:
        if not Path(path).is_dir() or subprocess.run(["runuser", "-u", owner, "--", "test", access, path]).returncode:
            run(["install", "-d", "-m0755", "-o", owner, "-g", str(pwd.getpwnam(owner).pw_gid), path])
    drop = Path("/etc/systemd/system/promtail.service.d/93-backend-fleet.conf")
    if atomic(drop, (BASE / "promtail.conf").read_bytes()):
        run(["systemctl", "daemon-reload"])
    # Under pipefail, a refused DNS query is an observation and the top-ten reader must drain sort.
    dns = '  answers=$(dig +time=2 +tries=1 +short "$host" @1.1.1.1 2>/dev/null | sed \'/^$/d\' | wc -l)'
    ranked = """' "$SCAN_FILE" | sort -nr | """
    for name, old, new in (
        ("node_reachability.sh", dns, dns + " || answers=0"),
        ("node_dir_usage.sh", ranked + "head -n 10)", ranked + "sed -n '1,10p')"),
    ):
        collector = Path("/usr/local/bin") / name
        if collector.is_file():
            source = collector.read_text()
            if old in source.splitlines():
                data = "\n".join(new if line == old else line for line in source.split("\n")).encode()
                run(["bash", "-n"], input=data)
                st = collector.stat()
                atomic(collector, data, st.st_mode & 0o777)
                os.chown(collector, st.st_uid, st.st_gid)


def managed_browser(user, fresh=False):
    account = pwd.getpwnam(user)
    home = Path(account.pw_dir)
    path = home / ".config/systemd/user/server_py.service.d/95-backend-fleet-release.conf"
    launcher = "/usr/local/lib/backend-fleet/browser-session"
    if fresh:
        server = home / "Desktop/py/server_py"
        body = (f'[Service]\nExecStartPre=\nExecStart=\nExecStart=/usr/bin/xvfb-run -a -s "-screen 0 1600x1000x24 -nolisten tcp" '
                f'{launcher} {server}/venv/bin/python {server}/z_grpc_server.py\n')
    else:
        body = path.read_text() if path.is_file() else ""
        if launcher not in body or re.search(r"(?m)^ExecStop=", body):
            return
    # systemd owns this private X server and all its children. The legacy process-name kill also matches its own shell.
    body = body.replace("[Service]\n", "[Service]\nExecStop=\nKillMode=control-group\n", 1)
    if atomic(path, body.encode()):
        os.chown(path, account.pw_uid, account.pw_gid)
        if not fresh:
            ctl(user, "user", "daemon-reload")


def git(user, project, *args):
    return (
        run(["runuser", "-u", user, "--", "git", "-C", str(project), *args], stdout=subprocess.PIPE)
        .stdout.decode()
        .strip()
    )


def verify_files(src, manifest):
    for name, expected in manifest["files"].items():
        if Path(name).name != name or checksum(src / name) != expected:
            raise ValueError("Release digest mismatch: " + name)


def capture_source(project, revision, destination, user):
    """Package one real Git commit, including its shallow boundary, from any installed checkout."""
    with tempfile.TemporaryDirectory(prefix="fleet-source-") as dirname:
        repo = Path(dirname)
        shutil.chown(repo, user=user)
        git(user, repo, "init", "--quiet", "--bare", "--initial-branch=release")
        git(user, repo, "-c", "pack.threads=1", "-c", "pack.windowMemory=32m",
            "fetch", "--quiet", "--no-tags", "--no-write-fetch-head", "--depth=1",
            project.as_uri(), revision + ":refs/heads/release")
        if git(user, repo, "rev-parse", "HEAD") != revision:
            raise ValueError("Captured Git revision differs from " + str(project))
        # Only the Git object database and release reference are needed for local fetch.
        with tarfile.open(destination, "w") as archive:
            for name in ("HEAD", "config", "objects", "refs", "packed-refs", "shallow"):
                if (repo / name).exists():
                    archive.add(repo / name, arcname=name)


def capture(out, user, application_data=None):
    account = pwd.getpwnam(user)
    home = Path(account.pw_dir)
    if any(out.iterdir()):
        raise SystemExit("Use a new release directory")
    os.chown(out, account.pw_uid, account.pw_gid)
    manifest = {"user": user, "home": str(home), "repos": {}}
    timers = run(
        [
            "runuser",
            "-u",
            user,
            "--",
            "env",
            "XDG_RUNTIME_DIR=/run/user/" + str(account.pw_uid),
            "systemctl",
            "--user",
            "list-units",
            "--type=timer",
            "--state=active",
            "--no-legend",
            "--plain",
            "--no-pager",
            "tradebot-*.timer",
        ],
        capture_output=True,
        text=True,
    ).stdout
    manifest["tradebot_timers"] = [
        row.split()[0] for row in timers.splitlines() if row.split() and row.split()[0].startswith("tradebot-")
    ]
    if not manifest["tradebot_timers"] and not Path("/run/backend-fleet/funded").is_file():
        saved = STATE / "stock-timers.json"
        if saved.is_file():
            intended = load_json(saved)
            if not isinstance(intended, list) or not all(re.fullmatch(r"tradebot-[a-z0-9-]+\.timer", t) for t in intended):
                raise ValueError("Invalid enrolled timer inventory")
            manifest["tradebot_timers"] = intended
    paths = {Path("/") / s for s in SYSTEM_FILES}
    roles = json.loads((BASE / "roles.json").read_text())
    for manager, group in roles.items():
        folder = Path("/etc/systemd/system") if manager == "system" else home / ".config/systemd/user"
        names = set(group["start"] + group["guard"] + group["funded"])
        names.update(
            p.name for p in folder.glob("tradebot-*") if p.suffix in (".service", ".target", ".timer", ".path")
        )
        for name in names:
            unit = folder / name
            if unit.is_file():
                paths.add(unit)
            paths.update(p for p in (folder / (name + ".d")).glob("*.conf") if "backend-fleet" not in p.name)
    paths.update((home / ".local/bin").glob("tradebot*"))
    for path in [
        "Jts/jts.ini",
        "Desktop/cv/out/sydney/android",
        "Desktop/js/leospecial/.next",
        "Desktop/kotlin/backend/server/build/install/server",
        "Desktop/kotlin/backend/dashboard/web/build/dist/wasmJs/productionExecutable",
    ]:
        paths.add(home / path)
    # The existing Leo unit selects this Node distribution explicitly.
    cmd = run(
        [
            "runuser",
            "-u",
            user,
            "--",
            "env",
            "XDG_RUNTIME_DIR=/run/user/" + str(account.pw_uid),
            "systemctl",
            "--user",
            "show",
            "frontend_leo",
            "-p",
            "ExecStart",
            "--value",
        ],
        capture_output=True,
        text=True,
    ).stdout
    node = re.search(r"(/[^ ;]+/versions/node/v[\d.]+)/bin/npm", cmd)
    if node:
        paths.add(Path(node[1]))
    gateway = home / ".local/share/tradebot/ibgateway"
    if gateway.exists():
        real = gateway.resolve()
        manifest["gateway_dir"] = str(real.relative_to(home))
        for name in (
            "jars",
            "jre",
            ".install4j",
            "data/audit.xsl",
            "data/auditsummary.xsl",
            "ibgateway",
            "ibgateway.vmoptions",
        ):
            paths.add(real / name)
        jre = real / "jre"
        if jre.is_symlink() and jre.resolve().is_relative_to(home):
            paths.add(jre.resolve())
    for rel in REPOS:
        project = home / rel
        name = project.name
        rev = git(user, project, "rev-parse", "HEAD")
        remotes = git(user, project, "remote").splitlines()
        remote = git(user, project, "remote", "get-url", "origin") if "origin" in remotes else ""
        match = re.fullmatch(r"(?:git@github.com:|https://github.com/)([\w.-]+/[\w.-]+?)(?:\.git)?", remote)
        item = {"revision": rev, "github": match[1] if match else None, "snapshot": name + ".git.tar"}
        capture_source(project, rev, out / item["snapshot"], user)
        # Preserve tracked worktree changes as deployed, including the Leo site's local edits.
        diff = run(
            ["runuser", "-u", user, "--", "git", "-C", str(project), "diff", "--binary", "HEAD"],
            capture_output=True,
        ).stdout
        if diff:
            patch = out / (name + ".patch")
            patch.write_bytes(diff)
            item["patch"] = patch.name
        manifest["repos"][rel] = item
    from service_credentials import PRIVATE_SYSTEM_FILES
    manifest["private_system_files"] = {
        name: checksum(path) for name, path in PRIVATE_SYSTEM_FILES.items() if path in paths and path.is_file()
    }
    paths.difference_update(PRIVATE_SYSTEM_FILES.values())
    present = sorted(str(p.relative_to("/")) for p in paths if p.exists())
    run(
        [
            "tar",
            "-C",
            "/",
            "--exclude=*.bak*",
            "--exclude=*/.next/cache",
            "--exclude=*~",
            "-czf",
            str(out / "runtime.tar.gz"),
            "--null",
            "-T",
            "-",
        ],
        input=b"\0".join(s.encode() for s in present) + b"\0",
    )
    if application_data is None:
        capture_data(out)
    else:
        donor = load_json(application_data / "release.json")
        for name in ("database.dump", "grafana.db"):
            shutil.copyfile(application_data / name, out / name)
            if checksum(out / name) != donor["files"][name]:
                raise ValueError("Application export changed: " + name)
        manifest["application_data_receipt_sha256"] = checksum(application_data / "release.json")
    python_runtime.capture(out, home)
    manifest["files"] = {p.name: checksum(p) for p in out.iterdir() if p.is_file()}
    write_manifest = out / "release.json"
    write_manifest.write_text(json.dumps(manifest, indent=2) + "\n")
    for p in out.iterdir():
        os.chown(p, account.pw_uid, account.pw_gid)
        p.chmod(0o600)
    print(f"Captured {len(present)} runtime roots and {len(REPOS)} source revisions", flush=True)


def capture_data(out):
    # These are consistent application exports. Never copy a running PostgreSQL or SQLite data directory.
    with (out / "database.dump").open("wb") as stream:
        run(["runuser", "-u", "postgres", "--", "pg_dump", "-Fc", "--no-owner", "-d", "x"], stdout=stream)
    grafana = Path("/var/lib/grafana/grafana.db")
    with (
        sqlite3.connect(f"file:{grafana}?mode=ro", uri=True) as src,
        sqlite3.connect(out / "grafana.db") as dst,
    ):
        src.backup(dst)


def sync_sources(src, user, manifest):
    with (STATE / "sources.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        checkout_sources(src, user, manifest)


def checkout_sources(src, user, manifest):
    home = Path(pwd.getpwnam(user).pw_dir)
    for rel, item in manifest["repos"].items():
        if rel not in REPOS:
            raise ValueError("Unexpected repository path")
        project = home / rel
        as_user = ["runuser", "-u", user, "--"]
        run([*as_user, "mkdir", "-p", str(project)])
        if not (project / ".git").exists():
            git(user, project, "init", "--quiet")
        existing = subprocess.run(
            [*as_user, "git", "-C", str(project), "rev-parse", "--verify", "HEAD"],
            capture_output=True,
            text=True,
        ).stdout.strip()
        repo = item["github"]
        if repo:
            key = home / ".ssh/backend-fleet" / ("git-" + repo.replace("/", "-"))
            url = "https://github.com/" + repo + ".git"
            if key.is_file():
                url = "git@github.com:" + repo + ".git"
                ssh = [
                    "ssh",
                    "-o",
                    "BatchMode=yes",
                    "-o",
                    "IdentitiesOnly=yes",
                    "-o",
                    "StrictHostKeyChecking=yes",
                    "-o",
                    "UserKnownHostsFile=" + str(key.parent / "github_known_hosts"),
                    "-i",
                    str(key),
                ]
                git(user, project, "config", "core.sshCommand", shlex.join(ssh))
            if "origin" not in git(user, project, "remote").splitlines():
                git(user, project, "remote", "add", "origin", url)
            source = "origin"
        if item.get("bundle"):
            source = str(src / item["bundle"])
        if existing != item["revision"]:
            if existing and git(user, project, "status", "--porcelain", "--untracked-files=no"):
                raise SystemExit(f"Preserving local modifications in {project}")
            if item.get("snapshot"):
                archive_name = item["snapshot"]
                if Path(archive_name).name != archive_name or checksum(src / archive_name) != manifest["files"][archive_name]:
                    raise ValueError("Source archive digest mismatch for " + rel)
                with tempfile.TemporaryDirectory(prefix="fleet-checkout-") as dirname:
                    repo_dir = Path(dirname)
                    shutil.chown(repo_dir, user=user)
                    run([*as_user, "tar", "--no-same-owner", "-C", str(repo_dir), "-xf", str(src / archive_name)])
                    if git(user, repo_dir, "rev-parse", "HEAD") != item["revision"]:
                        raise ValueError("Unexpected release commit for " + rel)
                    git(user, project, "fetch", "--quiet", "--no-tags", "--update-shallow", repo_dir.as_uri(), "HEAD")
            elif item.get("bundle"):
                git(user, project, "fetch", "--quiet", source, "HEAD")
            else:
                git(user, project, "fetch", "--quiet", "--depth=1", source, item["revision"])
            git(user, project, "checkout", "--quiet", "--detach", item["revision"])
        if "patch" in item:
            delta = str(src / item["patch"])
            reverse = subprocess.run(
                [*as_user, "git", "-C", str(project), "apply", "--reverse", "--check", delta],
                capture_output=True,
            )
            if reverse.returncode:
                git(user, project, "apply", delta)
        print("Source ready:", rel, item["revision"][:12], flush=True)


def install(src, user, manifest):
    home = Path(pwd.getpwnam(user).pw_dir)
    if any((Path("/run/backend-fleet") / name).exists() for name in ("funded", "broker-session")):
        raise SystemExit("Commissioned broker installation requires a protected handover")
    if str(home) != manifest["home"]:
        raise SystemExit("The captured units require service home " + manifest["home"])
    if Path("/run/backend-fleet/primary").exists():
        raise SystemExit("Stage a release while this node is standby")
    if subprocess.run(["systemctl", "is-active", "--quiet", "backend.service"]).returncode == 0:
        raise SystemExit("Use in-place adoption for an existing running backend")
    verify_files(src, manifest)
    sync_sources(src, user, manifest)
    # GNU tar creates unnamed parent directories as root. Service-user checkouts,
    # Node runtimes and launchers must remain traversable after a fresh rollout or retry.
    account = pwd.getpwnam(user)
    parents = set()
    with tarfile.open(src / "runtime.tar.gz", "r:gz") as archive:
        for member in archive:
            rel = Path(member.name)
            if rel.is_absolute() or ".." in rel.parts:
                raise ValueError("Unsafe release path")
            path = Path("/") / rel
            if path.is_relative_to(home):
                parents.update(p for p in path.parents if p != home and p.is_relative_to(home))
    for parent in sorted(parents, key=lambda p: len(p.parts)):
        if not parent.exists():
            parent.mkdir(mode=0o750)
            os.chown(parent, account.pw_uid, account.pw_gid)
        elif not parent.is_symlink() and parent.stat().st_uid == 0 and parent.stat().st_mode & 0o055 == 0:
            os.chown(parent, account.pw_uid, account.pw_gid)
    run(["tar", "-C", "/", "--no-overwrite-dir", "-xzf", str(src / "runtime.tar.gz")])
    monitoring()
    if "tradebot_timers" in manifest:
        atomic(STATE / "stock-timers.json", json.dumps(manifest["tradebot_timers"]).encode(), 0o600)
    if "gateway_dir" in manifest:
        link = home / ".local/share/tradebot/ibgateway"
        target = home / manifest["gateway_dir"]
        if not link.exists():
            link.symlink_to(target)
    # Service versions are deployed by the fleet release. Leave Git hooks and upstream worktrees intact.
    managed_browser(user, fresh=True)
    configure(user)
    python_environments(user, src, manifest)
    as_user = ["runuser", "-u", user, "--"]
    leo = home / "Desktop/js/leospecial"
    node_dirs = sorted((home / ".nvm/versions/node").glob("*/bin/npm"))
    if not node_dirs:
        raise RuntimeError("Leo's Node runtime is missing")
    npm = node_dirs[-1]
    run(
        [
            *as_user,
            "env",
            "PATH=" + str(npm.parent) + ":" + os.defpath,
            str(npm),
            "ci",
            "--omit=dev",
            "--no-audit",
            "--no-fund",
        ],
        cwd=leo,
    )
    atomic(
        STATE / "staged.json",
        json.dumps({"release_sha256": checksum(src / "release.json"), "source": str(src)}).encode(),
        0o600,
    )
    print("Service software staged. Database import and readiness are required before election.")


def python_environments(user, src, manifest):
    home = Path(pwd.getpwnam(user).pw_dir)
    py = home / ".local/share/backend-fleet/tools"
    as_user = ["runuser", "-u", user, "--"]
    run([*as_user, "python3", "-m", "venv", str(py)])
    run([*as_user, str(py / "bin/pip"), "install", "--disable-pip-version-check", "uv==0.9.7"])
    uv = str(py / "bin/uv")
    run([*as_user, uv, "python", "install", "3.13.7"])
    for path, env in [
        ("Desktop/py/server_py", "Desktop/py/server_py/venv"),
        ("Desktop/py/arcana", "Desktop/py/arcana/.venv"),
        ("Desktop/py/tradebot", ".local/share/tradebot/venv"),
    ]:
        venv = home / env
        if Path(env) == python_runtime.PREFIX and python_runtime.INDEX in manifest["files"]:
            python_runtime.install(src, user, manifest)
            continue
        if not (venv / "bin/python").exists():
            run([*as_user, uv, "venv", "--seed", "--python", "3.13.7", str(venv)])
        run(
            [*as_user, uv, "pip", "install", "--python", str(venv / "bin/python"), "-r", "requirements.txt"],
            cwd=home / path,
        )
    index = load_json(src / python_runtime.INDEX) if python_runtime.INDEX in manifest["files"] else None
    market_inputs(user, index)


def market_inputs(user, software=None):
    home = Path(pwd.getpwnam(user).pw_dir)
    project = home / "Desktop/py/tradebot"
    reporting_unit(user, project)
    if (STATE / "config.json").is_file() and not (STATE / "native-trading.json").exists() and not any(
        (RUN / name).exists() for name in ("funded", "broker-session", "broker-owner")
    ):
        # These stock dispatchers read both files before deciding which calendar is due.
        # Leave the timers installed. Remove the staging condition before native source adoption.
        needed = ("live_capital_plan.json", "active_strategy_integrity.json")
        selection_present = all((project / "db/calibration" / name).is_file() for name in needed)
        gate = "[Unit]\n" + "".join("ConditionPathExists=%h/Desktop/py/tradebot/db/calibration/" + n + "\n" for n in needed)
        changed = False
        for champion in ("gold", "mcl"):
            path = Path("/etc/systemd/user") / f"tradebot-{champion}-schedule.service.d/95-backend-fleet-selection.conf"
            if not selection_present:
                changed = atomic(path, gate.encode()) or changed
            elif path.is_file() and path.read_text() == gate:
                path.unlink()
                changed = True
        if changed:
            ctl(user, "user", "daemon-reload")
    python = str(home / ".local/share/tradebot/venv/bin/python")
    owner = ["runuser", "-u", user, "--", python]
    probe = [*owner, "-c", "from tradebot.live.common.gateway_process import __file__"]
    if subprocess.run(probe, cwd="/", capture_output=True).returncode:
        run([*owner, "-m", "pip", "install", "--no-deps", "--editable", str(project)])
    run(probe, cwd="/")
    manifest = load_json(project / "backtests/core/evidence/documented-return-inputs/manifest.json")
    files = manifest["files"]
    absent = [name for name in files if not (project / name).is_file()]
    if absent:
        run(
            [
                "runuser",
                "-u",
                user,
                "--",
                str(home / ".local/share/tradebot/venv/bin/python"),
                "-m",
                "tradebot.backtest.tools.cache_ops",
                "returns",
                "--bootstrap-only",
            ],
            cwd=project,
        )
    restored = set(absent)
    for name, meta in files.items():
        path = project / name
        if not path.is_file() or (
            (meta["immutable"] or name in restored) and checksum(path) != meta["sha256"]
        ):
            raise ValueError("Invalid Tradebot market input: " + name)
    print(
        "Tradebot market inputs",
        len(files),
        "present,",
        len(restored),
        "restored; documentary snapshot",
        manifest["captured_at_utc"],
        flush=True,
    )
    authority = project / "db/calibration/active_strategy_integrity.json"
    if not authority.is_file():
        return
    if software is None and (STATE / "staged.json").is_file():
        stage = load_json(STATE / "staged.json")
        src = Path(stage["source"])
        if (src / python_runtime.INDEX).is_file():
            index = src / python_runtime.INDEX
            if (checksum(src / "release.json") != stage["release_sha256"]
                    or checksum(index) != load_json(src / "release.json")["files"][index.name]):
                raise ValueError("Staged Tradebot software reference has changed")
            software = load_json(index)
    if software is not None:
        python_runtime.check_commissioning(home, software)
        if python_runtime.inventory(home / python_runtime.PREFIX) != software:
            raise ValueError("The installed environment differs from its sealed Tradebot software")
        return
    recorded = load_json(authority)["coverage"]["python"]["packages"]
    as_user = ["runuser", "-u", user, "--"]
    script = "import importlib.metadata as m,json;print(json.dumps({d.metadata['Name'].lower().replace('_','-'):d.version for d in m.distributions()}))"
    installed = json.loads(run([*as_user, python, "-c", script], capture_output=True, text=True).stdout)
    wanted = [
        f"{pkg}=={entry['version']}"
        for pkg, entry in recorded.items()
        if installed.get(pkg.lower().replace("_", "-")) != entry["version"]
    ]
    if wanted:
        run(
            [
                *as_user,
                python,
                "-m",
                "pip",
                "install",
                "--disable-pip-version-check",
                "--find-links",
                "deploy/vendor",
                *wanted,
            ],
            cwd=project,
        )
    print("Verified commissioned Python versions for", len(recorded), "packages.", flush=True)


def reporting_unit(user, project):
    """Install the resident Bot reader when supplied by this Tradebot release."""
    unit = "tradebot-portfolio-reader.service"
    source = project / "deploy/systemd" / unit
    if not source.is_file():
        return
    dest = Path(pwd.getpwnam(user).pw_dir) / ".config/systemd/user" / unit
    if dest.exists() or dest.is_symlink():
        if not dest.is_file() or dest.read_bytes() != source.read_bytes():
            raise ValueError("The installed Bot reader differs from this release")
        return
    run(["runuser", "-u", user, "--", "install", "-D", "-m", "0644", str(source), str(dest)])
    uid = pwd.getpwnam(user).pw_uid
    run(["runuser", "-u", user, "--", "env", f"XDG_RUNTIME_DIR=/run/user/{uid}", "systemctl", "--user", "daemon-reload"])


def tools(user):
    home = Path(pwd.getpwnam(user).pw_dir)
    as_user = ["runuser", "-u", user, "--"]
    node = home / ".nvm/versions/node/v22.21.1/bin"
    if not (node / "node").is_file():
        raise SystemExit("Missing released Node runtime")
    npm_env = ["env", "PATH=" + str(node) + ":" + str(home / ".local/bin") + ":" + os.defpath]
    binary = home / ".local/bin/codex"
    installed = (
        subprocess.run([*as_user, *npm_env, str(binary), "--version"], capture_output=True, text=True).stdout
        if binary.exists()
        else ""
    )
    if installed.strip() != "codex-cli 0.172.0":
        run(
            [
                *as_user,
                *npm_env,
                str(node / "npm"),
                "install",
                "--global",
                "--prefix",
                str(home / ".local"),
                "@openai/codex@0.172.0",
                "--no-audit",
                "--no-fund",
            ]
        )
    bin_dir = home / ".local/bin"
    for exe in ("node", "npm"):
        link = bin_dir / exe
        if not link.exists():
            run([*as_user, "ln", "-s", str(node / exe), str(link)])
    base = home / ".sdkman/candidates/kotlin"
    current = base / "current"
    fixed = base / "2.1.10"
    if not (current / "bin/kotlin").is_file():
        run([*as_user, "mkdir", "-p", str(base)])
        if not (fixed / "bin/kotlin").is_file():
            with tempfile.TemporaryDirectory(prefix="fleet-kotlin-") as tmp:
                archive = Path(tmp) / "compiler.zip"
                url = (
                    "https://github.com/JetBrains/kotlin/releases/download/v2.1.10/kotlin-compiler-2.1.10.zip"
                )
                run(["curl", "-fLsS", "--retry", "3", url, "-o", str(archive)])
                expected = run(
                    ["curl", "-fLsS", "--retry", "3", url + ".sha256"], capture_output=True, text=True
                ).stdout.split()[0]
                if checksum(archive) != expected:
                    raise ValueError("Kotlin compiler checksum mismatch")
                run(["unzip", "-qo", str(archive), "-d", tmp])
                shutil.move(str(Path(tmp) / "kotlinc"), str(fixed))
                shutil.chown(fixed, user=user)
                run(["chown", "-R", user + ":" + str(pwd.getpwnam(user).pw_gid), str(fixed)])
        if not current.exists():
            run([*as_user, "ln", "-s", str(fixed), str(current)])
    print("Verified Node, npm, Codex and Kotlin CLI installations.", flush=True)


def inventory(user):
    home = Path(pwd.getpwnam(user).pw_dir)
    uid = str(pwd.getpwnam(user).pw_uid)
    report = {"packages": {}, "sources": {}, "units": {}, "files": {}, "missing": []}
    for owner, path, access in MONITOR_STORAGE:
        if not Path(path).is_dir() or subprocess.run(["runuser", "-u", owner, "--", "test", access, path]).returncode:
            report["missing"].append(owner + " access to " + path)
    packages = "git gh curl rsync ripgrep openssh-server google-chrome-stable openjdk-21-jdk-headless postgresql-17 grafana loki promtail prometheus prometheus-node-exporter prometheus-process-exporter".split()
    if (home / ".config/systemd/user/server_py.service.d/95-backend-fleet-release.conf").exists():
        packages += ["xvfb", "openbox", "xauth"]
    for pkg in packages:
        q = subprocess.run(
            ["dpkg-query", "-W", "-f=${db:Status-Abbrev} ${Version}", pkg], capture_output=True, text=True
        )
        if not q.stdout.startswith("ii"):
            report["missing"].append(pkg)
        else:
            report["packages"][pkg] = q.stdout.split()[-1]
    for rel in REPOS:
        if (home / rel / ".git").exists():
            report["sources"][rel] = git(user, home / rel, "rev-parse", "HEAD")
        else:
            report["missing"].append(rel)
    for path in [
        home / "Desktop/kotlin/backend/server/build/install/server/bin/server",
        home / "Desktop/kotlin/backend/dashboard/web/build/dist/wasmJs/productionExecutable/index.html",
        home / "Desktop/cv/out/sydney/android/index.html",
        home / "Desktop/js/leospecial/.next/BUILD_ID",
        home / "Desktop/py/server_py/venv/bin/python",
        home / "Desktop/py/arcana/.venv/bin/python",
        home / ".local/share/tradebot/venv/bin/python",
        home / ".local/share/tradebot/ibgateway/ibgateway",
        home / ".nvm/versions/node/v22.21.1/bin/node",
        home / ".local/bin/codex",
        home / ".sdkman/candidates/kotlin/current/bin/kotlin",
        Path("/etc/grafana/grafana.ini"),
        Path("/etc/prometheus/prometheus.yml"),
        Path("/etc/loki/config.yml"),
        Path("/etc/promtail/config.yml"),
        Path("/etc/q-reachability.env"),
        Path("/etc/backend-fleet/tunnel.yml"),
        Path("/usr/local/lib/backend-fleet/cloudflared"),
    ]:
        if not path.is_file():
            report["missing"].append(str(path))
        else:
            report["files"][str(path)] = str(path.resolve())
    roles = load_json(BASE / "roles.json")
    for manager in ("system", "user"):
        units = list(roles[manager]["start"])
        if manager == "user":
            units += [
                "tradebot-ib-gateway.service",
                "tradebot-es-schedule.service",
                "tradebot-mcl-schedule.service",
                "tradebot-gold-schedule.service",
                "tradebot-tqqq-continuous.service",
                "tradebot-tqqq-hf.service",
                "tradebot-news.service",
                "tradebot-strategy-returns.service",
            ]
            if (STATE / "stock-timers.json").exists():
                units += load_json(STATE / "stock-timers.json")
            if (home / "Desktop/py/tradebot/deploy/systemd/tradebot-portfolio-reader.service").is_file():
                units.append("tradebot-portfolio-reader.service")
        prefix = (
            []
            if manager == "system"
            else ["runuser", "-u", user, "--", "env", "XDG_RUNTIME_DIR=/run/user/" + uid]
        )
        cmd = [
            *prefix,
            "systemctl",
            *(["--user"] if manager == "user" else []),
            "show",
            "-p",
            "Id",
            "-p",
            "FragmentPath",
            "-p",
            "LoadState",
            *units,
        ]
        result = subprocess.run(cmd, capture_output=True, text=True)
        for block in result.stdout.strip().split("\n\n"):
            fields = dict(line.split("=", 1) for line in block.splitlines() if "=" in line)
            unit = fields.get("Id")
            if unit:
                report["units"][manager + "/" + unit] = fields.get("FragmentPath", "")
        report["missing"].extend(
            manager + "/" + unit for unit in units if not report["units"].get(manager + "/" + unit)
        )
    static = set(report["units"].values()) | {s for s in report["files"] if s.startswith("/etc/")}
    for manager in ("user", "system"):
        for dropin in (Path("/etc/systemd") / manager).glob("*.d/*"):
            if dropin.name in ("92-backend-fleet.conf", "93-backend-fleet.conf", "96-node-credentials.conf", "96-fleet-db.conf"):
                static.add(str(dropin))
    for path in (
        Path("/usr/local/lib/backend-fleet/browser-session"),
        home / ".config/systemd/user/server_py.service.d/95-backend-fleet-release.conf",
    ):
        if path.is_file():
            static.add(str(path))
    from service_credentials import declared

    for name, path in declared().items():
        if not path.is_file():
            report["missing"].append("backend credential " + name)
        else:
            run(["systemd-creds", "decrypt", "--name=" + name, str(path), "-"], stdout=subprocess.DEVNULL)
            static.add(str(path))
    run(
        [
            "runuser",
            "-u",
            user,
            "--",
            "env",
            "PATH=/usr/local/bin:/usr/bin:/bin",
            str(home / ".local/bin/codex"),
            "--version",
        ],
        capture_output=True,
    )
    import grp

    for group in run(
        ["systemctl", "show", "backend.service", "-p", "SupplementaryGroups", "--value"],
        capture_output=True,
        text=True,
    ).stdout.split():
        try:
            grp.getgrnam(group)
        except KeyError:
            report["missing"].append("backend supplementary group " + group)
    report["configuration"] = {s: checksum(Path(s)) for s in sorted(static) if s and Path(s).is_file()}
    return report


@contextlib.contextmanager
def offline_postgres():
    if subprocess.run(["systemctl", "is-active", "--quiet", "postgresql@17-main.service"]).returncode == 0:
        raise SystemExit("The PostgreSQL cluster must be offline before importing a release")
    pg = pwd.getpwnam("postgres")
    with tempfile.TemporaryDirectory(prefix="fleet-pg-") as directory:
        os.chown(directory, pg.pw_uid, pg.pw_gid)
        prefix = ["runuser", "-u", "postgres", "--"]
        pgctl = [*prefix, "/usr/lib/postgresql/17/bin/pg_ctl", "-D", "/var/lib/postgresql/17/main", "-w"]
        options = [
            "-c",
            "config_file=/etc/postgresql/17/main/postgresql.conf",
            "-c",
            "listen_addresses=",
            "-c",
            "unix_socket_permissions=0700",
            "-k",
            directory,
            "-p",
            "5439",
            "-c",
            "external_pid_file=" + directory + "/pg.pid",
        ]
        run([*pgctl, "-l", directory + "/postgres.log", "-o", shlex.join(options), "start"])
        try:
            yield [*prefix, "env", "PGHOST=" + directory, "PGPORT=5439"]
        finally:
            run([*pgctl, "-m", "fast", "stop"])


def restore(src, manifest, user):
    import secrets

    if Path("/run/backend-fleet/primary").exists():
        raise SystemExit("Refusing to restore over a fleet primary")
    for name in ["database.dump", "grafana.db"]:
        if checksum(src / name) != manifest["files"][name]:
            raise ValueError(name + " failed its release digest")
    previous = STATE / "data.json"
    saved = json.loads(previous.read_text()) if previous.exists() else {}
    digest = manifest["files"]["database.dump"]
    if saved.get("postgres") != digest:
        with offline_postgres() as prefix:
            psql = [*prefix, "psql", "-XAtq", "-v", "ON_ERROR_STOP=1", "-d", "postgres"]
            exists = run(
                [*psql, "-c", "SELECT datname FROM pg_database WHERE datname='x'"],
                capture_output=True,
                text=True,
            ).stdout.strip()
            if exists and not saved.get("postgres"):
                raise SystemExit("Existing PostgreSQL database x is not a managed restore. Adopt it in place.")
            role = run(
                [*psql, "-c", "SELECT rolname FROM pg_roles WHERE rolname='x'"], capture_output=True, text=True
            ).stdout.strip()
            envfile = Path("/etc/backend-fleet/db.env")
            if not envfile.exists():
                if role:
                    raise SystemExit(
                        "Existing database role x has no fleet credential. Preserve its configuration."
                    )
                atomic(envfile, ("DB_USER=x\nDB_PASSWORD=" + secrets.token_hex(32) + "\n").encode(), 0o600)
            password = envfile.read_text().split("DB_PASSWORD=")[1].strip()
            if not re.fullmatch("[0-9a-f]{64}", password):
                raise ValueError("Invalid local PostgreSQL credential")
            if not role:
                run(psql, input=("CREATE ROLE x LOGIN PASSWORD '" + password + "';\n").encode())
            stage = "fleet_" + digest[:12]
            pending = run(
                [*psql, "-c", f"SELECT datname FROM pg_database WHERE datname='{stage}'"],
                capture_output=True,
                text=True,
            ).stdout.strip()
            if pending:
                run([*prefix, "dropdb", stage])
            run([*prefix, "createdb", "-O", "x", stage])
            with (src / "database.dump").open("rb") as stream:
                run(
                    [
                        *prefix,
                        "pg_restore",
                        "--exit-on-error",
                        "--no-owner",
                        "--no-acl",
                        "--role=x",
                        "-d",
                        stage,
                    ],
                    stdin=stream,
                )
            sql = "BEGIN;\n"
            if exists:
                sql += f"ALTER DATABASE x RENAME TO fleet_previous_{saved['postgres'][:12]};\n"
            sql += f"ALTER DATABASE {stage} RENAME TO x;\nCOMMIT;\n"
            run(psql, input=sql.encode())
            saved["postgres"] = digest
            atomic(previous, json.dumps(saved).encode(), 0o600)
        atomic(
            Path("/etc/systemd/system/backend.service.d/96-fleet-db.conf"),
            b"[Service]\nEnvironmentFile=/etc/backend-fleet/db.env\n",
        )
        run(["systemctl", "daemon-reload"])
    if saved.get("grafana") != manifest["files"]["grafana.db"]:
        if subprocess.run(["systemctl", "is-active", "--quiet", "grafana-server.service"]).returncode == 0:
            raise SystemExit("Grafana must be stopped before importing its database")
        with sqlite3.connect(f"file:{src / 'grafana.db'}?mode=ro", uri=True) as conn:
            if conn.execute("PRAGMA quick_check").fetchone() != ("ok",):
                raise ValueError("Invalid Grafana snapshot")
        target = Path("/var/lib/grafana/grafana.db")
        if target.exists():
            prior = target.with_name("grafana.before-fleet-" + checksum(target)[:12] + ".db")
            os.replace(target, prior)
            for suffix in ("-wal", "-shm"):
                side = Path(str(target) + suffix)
                if side.exists():
                    os.replace(side, Path(str(prior) + suffix))
        atomic(target, (src / "grafana.db").read_bytes(), 0o640)
        owner = pwd.getpwnam("grafana")
        os.chown(target, owner.pw_uid, owner.pw_gid)
        saved["grafana"] = manifest["files"]["grafana.db"]
        atomic(previous, json.dumps(saved).encode(), 0o600)
    print("Private PostgreSQL restore and Grafana integrity verified; both services are offline.")


def verify_release(src, user):
    home = Path(pwd.getpwnam(user).pw_dir)
    staged = load_json(STATE / "staged.json")
    if staged["release_sha256"] != checksum(src / "release.json"):
        raise SystemExit("Application release has not been staged")
    data = load_json(STATE / "data.json")
    manifest = load_json(src / "release.json")
    if python_runtime.INDEX in manifest["files"]:
        index = src / python_runtime.INDEX
        if (checksum(index) != manifest["files"][index.name]
                or python_runtime.inventory(home / python_runtime.PREFIX) != load_json(index)):
            raise ValueError("Installed Tradebot software differs from the commissioned release")
    from service_credentials import PRIVATE_SYSTEM_FILES
    for name, expected in manifest.get("private_system_files", {}).items():
        if checksum(PRIVATE_SYSTEM_FILES[name]) != expected:
            raise ValueError("Private service configuration differs from this release: " + name)
    if (
        data.get("postgres") != manifest["files"]["database.dump"]
        or data.get("grafana") != manifest["files"]["grafana.db"]
    ):
        raise SystemExit("Required application data release has not been restored")
    checks = [
        ("Desktop/py/server_py/venv/bin/python", "Desktop/py/server_py", "import grpc, selenium, _0_boot"),
        ("Desktop/py/arcana/.venv/bin/python", "Desktop/py/arcana", "import click,tree_sitter,openai"),
        (".local/share/tradebot/venv/bin/python", "Desktop/py/tradebot", "import tradebot,ibapi,ib_insync"),
    ]
    for exe, cwd, code in checks:
        run(["runuser", "-u", user, "--", str(home / exe), "-c", code], cwd=home / cwd)
    for p in [
        home / "Desktop/kotlin/backend/server/build/install/server/bin/server",
        home / ".local/share/tradebot/ibgateway/ibgateway",
        Path("/usr/bin/xvfb-run"),
    ]:
        if not os.access(p, os.X_OK):
            raise ValueError(str(p) + " is not installed")
    report = inventory(user)
    if report["missing"]:
        raise SystemExit("Missing service requirements: " + ", ".join(report["missing"]))
    atomic(
        STATE / "release.json",
        json.dumps({**staged, "data": data, "configuration": report["configuration"]}).encode(),
        0o600,
    )
    print("Service release and host prerequisites verified.")


def load_json(path):
    return json.loads(path.read_text())


def application_build(directory, user):
    """Install the already verified Gradle distributions and their matching source revision."""
    project = Path(pwd.getpwnam(user).pw_dir) / "Desktop/kotlin/backend"
    meta = load_json(directory / "build.json")
    if not re.fullmatch("[0-9a-f]{40}", meta["revision"]):
        raise ValueError("Invalid build revision")
    for path, digest in meta["files"].items():
        rel = Path(path)
        if rel.is_absolute() or ".." in rel.parts or checksum(directory / rel) != digest:
            raise ValueError("Invalid compiled release file: " + path)
    if git(user, project, "status", "--porcelain", "--untracked-files=no"):
        raise ValueError("Preserving modified backend checkout")
    if subprocess.run(["systemctl", "is-active", "--quiet", "backend.service"]).returncode == 0:
        raise SystemExit("Switch the application build only on a stopped backend")
    git(user, project, "fetch", "--quiet", str(directory / "source.bundle"), "HEAD")
    git(user, project, "merge", "--ff-only", meta["revision"])
    for name, target in [
        ("server", "server/build/install/server"),
        ("web", "dashboard/web/build/dist/wasmJs/productionExecutable"),
    ]:
        run(
            [
                "runuser",
                "-u",
                user,
                "--",
                "rsync",
                "-a",
                "--checksum",
                str(directory / name) + "/",
                str(project / target) + "/",
            ]
        )
    atomic(
        STATE / "backend-build.json",
        json.dumps({"revision": meta["revision"], "files": len(meta["files"])}).encode(),
        0o600,
    )
    print("Verified backend build and source", meta["revision"][:12])


def activate_replay_swap(target):
    if target.is_symlink() or target.stat().st_uid != 0 or target.stat().st_mode & 0o077:
        raise ValueError("Unexpected swap file ownership or permissions")
    label = run(
        ["blkid", "-p", "-s", "LABEL", "-o", "value", str(target)], capture_output=True, text=True
    ).stdout.strip()
    if label != "backend-fleet":
        raise ValueError("Unrecognized swap file")
    unit = run(
        ["systemd-escape", "--path", "--suffix=swap", str(target)], capture_output=True, text=True
    ).stdout.strip()
    changed = atomic(
        Path("/etc/systemd/system") / unit,
        (
            "[Unit]\nDescription=Fleet replay swap\n[Swap]\nWhat="
            + str(target)
            + "\n[Install]\nWantedBy=swap.target\n"
        ).encode(),
    )
    if changed:
        run(["systemctl", "daemon-reload"])
    live = {line.split()[0] for line in Path("/proc/swaps").read_text().splitlines()[1:]}
    if str(target) not in live or subprocess.run(["systemctl", "is-enabled", "--quiet", unit]).returncode:
        run(["systemctl", "enable", "--now", unit])
    if str(target) not in {line.split()[0] for line in Path("/proc/swaps").read_text().splitlines()[1:]}:
        raise ValueError("Swap did not activate")


def replay_swap(minimum_gib):
    """Meet the requested minimum by adding space while all active swap stays online."""
    if not 1 <= minimum_gib <= 128:
        raise ValueError("Invalid requested swap size")
    gib = 1024**3
    tolerance = 8 * 1024**2  # Kernel swap headers are excluded from SwapTotal.

    def available():
        return int(re.search(r"(?m)^SwapTotal:\s+(\d+)", Path("/proc/meminfo").read_text())[1]) * 1024

    with (STATE / "replay-swap.lock").open("a+b") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        for path in sorted(STATE.glob("replay*.swap")):
            if re.fullmatch(r"replay(?:-\d+)?\.swap", path.name):
                activate_replay_swap(path)
        missing = (minimum_gib * gib - available() - tolerance + gib - 1) // gib
        if missing > 0:
            if shutil.disk_usage(STATE).free < (missing + 1) * gib:
                raise ValueError("Insufficient free storage for swap")
            fs = run(["findmnt", "-n", "-o", "FSTYPE", "-T", str(STATE)], capture_output=True, text=True)
            if fs.stdout.strip() not in {"ext4", "xfs"}:
                raise ValueError("Use this filesystem's native swap provisioning")
            target, part = STATE / "replay.swap", 2
            while target.exists():
                target, part = STATE / f"replay-{part}.swap", part + 1
            with tempfile.NamedTemporaryFile(dir=STATE, delete=False) as handle:
                tmp = Path(handle.name)
            try:
                with tmp.open("r+b") as stream:
                    os.posix_fallocate(stream.fileno(), 0, missing * gib)
                run(["mkswap", "--label", "backend-fleet", str(tmp)], stdout=subprocess.DEVNULL)
                os.replace(tmp, target)
            finally:
                tmp.unlink(missing_ok=True)
            activate_replay_swap(target)
        if available() + tolerance < minimum_gib * gib:
            raise ValueError("Active swap is below the requested total")
        print("Verified at least", minimum_gib, "GiB total swap.")


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    p.add_argument(
        "action",
        choices=[
            "capture",
            "capture-data",
            "monitoring",
            "configure-installed",
            "check-files",
            "install",
            "sources",
            "restore",
            "verify",
            "tools",
            "audit",
            "adopt",
            "build",
            "caches",
            "replay-swap",
            "reporting-unit",
        ],
    )
    p.add_argument("directory", type=Path)
    p.add_argument("--user", default=os.getenv("SUDO_USER") or "x")
    p.add_argument("--application-data-from", type=Path, help="Use the sealed PostgreSQL and Grafana exports from the serving node")
    p.add_argument("--minimum-swap-gib", type=int, default=16)
    p.add_argument("--compressed", action="store_true", help="Use the measured 8 percent zswap pool for this node")
    args = p.parse_args()
    os.umask(0o077)
    root = args.directory.resolve()
    if args.action in ("monitoring", "configure-installed"):
        monitoring()
        if args.action == "configure-installed":
            managed_browser(args.user)
    elif args.action == "reporting-unit":
        reporting_unit(args.user, root)
    elif args.action == "replay-swap":
        replay_swap(args.minimum_swap_gib)
        if args.compressed:
            params = Path("/sys/module/zswap/parameters")
            if not all((params / name).is_file() for name in ("max_pool_percent", "enabled")):
                raise SystemExit("The running kernel does not expose zswap")
            config = Path("/etc/tmpfiles.d/backend-fleet-replay-zswap.conf")
            # Older Ubuntu kernels expose the packed allocator as an option, newer kernels use it directly.
            content = (f"w- {params}/zpool - - - - zsmalloc\n"
                       f"w {params}/max_pool_percent - - - - 8\nw {params}/enabled - - - - 1\n")
            atomic(config, content.encode())
            run(["systemd-tmpfiles", "--create", str(config)])
            if (params / "enabled").read_text().strip() != "Y" or (params / "max_pool_percent").read_text().strip() != "8":
                raise ValueError("The requested compressed swap pool did not activate")
            print("Verified an 8 percent compressed swap pool for this node and future boots.")
    elif args.action == "caches":
        market_inputs(args.user)
    elif args.action == "build":
        application_build(root, args.user)
    elif args.action == "tools":
        tools(args.user)
    elif args.action in ("audit", "adopt"):
        report = inventory(args.user)
        receipt = load_json(STATE / "release.json") if (STATE / "release.json").exists() else {}
        report["release_sha256"] = receipt.get("release_sha256")
        report["adopted"] = receipt.get("mode") == "adopt"
        report["configuration_drift"] = [
            key
            for key, value in receipt.get("configuration", {}).items()
            if report["configuration"].get(key) != value
        ]
        print(json.dumps(report, sort_keys=True))
        if report["missing"]:
            raise SystemExit(1)
        if args.action == "adopt":
            atomic(
                STATE / "release.json",
                json.dumps(
                    {
                        "mode": "adopt",
                        "sources": report["sources"],
                        "packages": report["packages"],
                        "configuration": report["configuration"],
                    }
                ).encode(),
                0o600,
            )
    elif args.action in ("capture", "capture-data"):
        if not root.exists() and root.is_relative_to(Path(pwd.getpwnam(args.user).pw_dir)):
            run(["runuser", "-u", args.user, "--", "mkdir", "-p", "-m", "700", str(root)])
        root.mkdir(parents=True, exist_ok=True, mode=0o700)
        if args.action == "capture":
            capture(root, args.user, args.application_data_from)
        else:
            if any(root.iterdir()):
                raise SystemExit("Use a new application export directory")
            capture_data(root)
            atomic(root / "release.json", json.dumps({"captured_at": time.time(), "files": {
                name: checksum(root / name) for name in ("database.dump", "grafana.db")
            }}).encode(), 0o600)
            for file in root.iterdir():
                shutil.chown(file, user=args.user)
    else:
        manifest = json.loads((root / "release.json").read_text())
        if args.action == "check-files":
            verify_files(root, manifest)
        elif args.action == "sources":
            sync_sources(root, args.user, manifest)
            python_environments(args.user, root, manifest)
        elif args.action == "restore":
            restore(root, manifest, args.user)
        elif args.action == "verify":
            verify_release(root, args.user)
        else:
            install(root, args.user, manifest)
            tools(args.user)
