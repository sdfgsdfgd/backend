"""Enroll using an already authenticated operator SSH connection. Private node keys never leave the device."""

import argparse
import hashlib
import fcntl
import json
from pathlib import Path
import shlex
import subprocess
import re
from uuid import UUID

from node import api
from role import atomic

BASE = Path(__file__).resolve().parent


def remote(host, *args, input=None, capture=False):
    return subprocess.run(
        ["ssh", "-o", "BatchMode=yes", host, shlex.join(args)],
        input=input,
        stdout=subprocess.PIPE if capture else None,
        check=True,
    ).stdout


def git_access(host, repos):
    # Each GitHub deploy key belongs to exactly one node and repository. Public repos use HTTPS.
    meta = json.loads(subprocess.check_output(["gh", "api", "meta"]))
    keys = "\n".join("github.com " + k for k in meta["ssh_keys"]) + "\n"
    remote(
        host,
        "sh",
        "-c",
        "umask 077; mkdir -p ~/.ssh/backend-fleet; cat > ~/.ssh/backend-fleet/github_known_hosts",
        input=keys.encode(),
    )
    for repo in sorted(set(repos)):
        name = repo.replace("/", "-")
        info = json.loads(subprocess.check_output(["gh", "api", "repos/" + repo]))
        if not info["private"]:
            continue
        generate = 'set -e; umask 077; k="$HOME/.ssh/backend-fleet/git-$1"; [ -f "$k" ] || ssh-keygen -q -t ed25519 -N "" -C "$1" -f "$k"; cat "$k.pub"'
        public = remote(host, "sh", "-c", generate, "fleet-key", name, capture=True).decode().strip()
        endpoint = "repos/" + repo + "/keys"
        pages = json.loads(
            subprocess.check_output(["gh", "api", "--paginate", "--slurp", endpoint + "?per_page=100"])
        )
        key = " ".join(public.split()[:2])
        if any(row["key"] == key for page in pages for row in page):
            continue
        data = json.dumps({"title": f"Fleet {host} · {key[-9:]}", "key": key, "read_only": True}).encode()
        subprocess.run(["gh", "api", endpoint, "--input", "-", "--silent"], input=data, check=True)
        print("Registered read-only Git access for", repo, flush=True)


def copy_seed(source, directory, target, destination):
    if source == target and directory == destination:
        return
    remote(target, "mkdir", "-p", "-m", "700", destination)
    with subprocess.Popen(
        ["ssh", "-o", "BatchMode=yes", source, shlex.join(["tar", "-C", directory, "-cf", "-", "."])],
        stdout=subprocess.PIPE,
    ) as sender:
        receiver = subprocess.run(
            ["ssh", "-o", "BatchMode=yes", target, shlex.join(["tar", "-C", destination, "-xf", "-"])],
            stdin=sender.stdout,
        )
        sender.stdout.close()
        if sender.wait() or receiver.returncode:
            raise SystemExit("Authenticated seed transfer failed")


def seed_manifest(preferred, release, ingress, pin, members):
    if not pin:
        return preferred, remote(preferred, "cat", release + "/release.json", capture=True)
    if not re.fullmatch("[0-9a-f]{64}", pin):
        raise ValueError("Invalid software release fingerprint")
    routes = {member["ssh"]: str(UUID(node)) for node, member in members.items()}
    hosts = dict.fromkeys([preferred, *routes])
    for host in hosts:
        expected_id = routes.get(host, "")
        check = (
            'set -eu; if [ -n "$1" ]; then [ "$(cat /run/backend-fleet/node-id)" = "$1" ]; fi; '
            'for f in config.yml credential.json cloudflared; do test -r "$3/$f"; done; cat "$2/release.json"'
        )
        try:
            read = subprocess.run(
                ["ssh", "-o", "BatchMode=yes", "-o", "StrictHostKeyChecking=yes", "-o", "ConnectTimeout=5",
                 host, shlex.join(["sh", "-c", check, "fleet-seed", expected_id, release, ingress])],
                capture_output=True, timeout=12,
            )
        except subprocess.TimeoutExpired:
            continue
        if read.returncode == 0 and hashlib.sha256(read.stdout).hexdigest() == pin:
            return host, read.stdout
    raise SystemExit("The pinned software release is unavailable on the selected seed routes")


def service_credentials(seed, target, private_files=None):
    tool = ".local/share/backend-fleet/stage/service_credentials.py"
    for host in (seed, target):
        remote(host, "mkdir", "-p", "-m", "700", ".local/share/backend-fleet/stage")
        subprocess.run(["scp", str(BASE / "service_credentials.py"), str(BASE / "role.py"),
                        host + ":.local/share/backend-fleet/stage/"], check=True)
    command = ["sudo", "-n", "python3", tool]
    flags = ["--system-file"] if private_files is not None else []
    wanted = private_files
    if wanted is None:
        listed = json.loads(remote(seed, *command, "list", capture=True))
        wanted = {name: entry["source_sha256"] for name, entry in listed.items()}
    installed = json.loads(remote(target, *command, "installed", *flags, capture=True))
    for name, fingerprint in wanted.items():
        if installed.get(name) == fingerprint:
            continue
        options = [*flags, "--name", name, "--fingerprint", fingerprint]
        read = shlex.join([*command, "send", *options])
        write = shlex.join([*command, "receive", *options])
        with subprocess.Popen(["ssh", "-o", "BatchMode=yes", seed, read], stdout=subprocess.PIPE) as sender:
            receiver = subprocess.run(["ssh", "-o", "BatchMode=yes", target, write], stdin=sender.stdout)
            sender.stdout.close()
            if sender.wait() or receiver.returncode:
                raise SystemExit("Private application configuration transfer failed")
    if flags and any(installed.get(k) != v for k, v in wanted.items()):
        remote(target, "sudo", "-n", "systemctl", "daemon-reload")
    verified = json.loads(remote(target, *command, "installed", *flags, capture=True))
    if any(verified.get(k) != v for k, v in wanted.items()):
        raise ValueError("Application configuration did not verify on the enrolled host")
    print("Verified private application configuration on", target, flush=True)


def finish_release(args, stage, release, home):
    service_credentials(args.seed, args.host)
    for kind, directory in [("market", args.market), *(("journals", d) for d in args.journals or [])]:
        if not directory:
            continue
        if not re.fullmatch(r"/[a-zA-Z0-9_./-]+", directory) or ".." in Path(directory).parts:
            raise ValueError("Invalid seed directory")
        name = kind + ".json"
        digest = remote(args.seed, "sha256sum", directory + "/" + name, capture=True).split()[0]
        dest = home + "/.local/share/backend-fleet/" + kind + "/" + Path(directory).name
        stat = remote(
            args.host, "sh", "-c", 'test ! -f "$1" || sha256sum "$1"', "seed", dest + "/" + name, capture=True
        )
        if stat.split()[:1] != [digest]:
            peer = str(
                UUID(remote(args.seed, "cat", "/run/backend-fleet/node-id", capture=True).decode().strip())
            )
            remote(args.host, "mkdir", "-p", "-m", "700", dest)
            remote(
                args.host,
                "rsync",
                "-az",
                "--compress-choice=zstd",
                "--partial",
                "--timeout=180",
                "fleet-" + peer + ":" + directory + "/",
                dest + "/",
            )
        if remote(args.host, "sha256sum", dest + "/" + name, capture=True).split()[0] != digest:
            raise ValueError("Seed manifest mismatch")
        remote(args.host, "python3", stage + "/tradebot_data.py", "seed", dest)
    remote(args.host, "sudo", "-n", stage + "/enroll", "caches")
    present = remote(
        args.host,
        "sh",
        "-c",
        "if sudo -n test -d /etc/backend-fleet/broker-credentials/current; then echo yes; fi",
        capture=True,
    )
    if present.strip() == b"yes":
        remote(args.host, "sudo", "-n", "python3", stage + "/broker_credentials.py", "check")
        remote(args.host, "sudo", "-n", "python3", stage + "/broker_credentials.py", "configure")
        if args.broker_profile:
            directory=args.broker_profile
            if not re.fullmatch(r"/[a-zA-Z0-9_./-]+",directory) or ".." in Path(directory).parts:
                raise ValueError("Invalid private broker profile directory")
            dest=home+"/.local/share/backend-fleet/gateway-profile/"+Path(directory).name
            peer=str(UUID(remote(args.seed,"cat","/run/backend-fleet/node-id",capture=True).decode().strip()))
            remote(args.host,"mkdir","-p","-m","700",dest)
            names=("profile.json","jts.ini","ibg.xml","ibgateway.vmoptions","expected-effective.json")
            remote(args.host,"rsync","-a","--files-from=-","fleet-"+peer+":"+directory+"/",dest+"/",
                   input=("\n".join(names)+"\n").encode())
            remote(args.host,"python3",stage+"/gateway_profile.py","install",dest)
    remote(args.host, "sudo", "-n", stage + "/enroll", "verify", release)


def main():
    p = argparse.ArgumentParser()
    p.add_argument("host", help="Existing verified SSH alias")
    p.add_argument("--name")
    p.add_argument("--ssh-host", help="SSH endpoint advertised to peers")
    p.add_argument("--registry")
    p.add_argument("--legacy-url")
    p.add_argument("--admin-file", type=Path, default=Path.home() / ".config/backend-fleet/admin.key")
    p.add_argument("--observe", action="store_true", help="Leave existing workload startup untouched")
    p.add_argument("--adopt", action="store_true", help="Verify and reuse an existing native installation")
    p.add_argument("--membership-only", action="store_true", help="Enroll while staging a release separately")
    p.add_argument("--hold", action="store_true", help="Finish provisioning with automatic takeover held")
    p.add_argument("--profile", type=Path, default=Path.home() / ".config/backend-fleet/rollout.json")
    p.add_argument("--socks-port", type=int)
    p.add_argument("--replay-swap-gib", type=int, help="Verify this total swap capacity and configure bounded zswap on this node")
    p.add_argument("--git-access", nargs="+", metavar="OWNER/REPO")
    p.add_argument(
        "--seed", help="Trusted SSH host holding the private service release and dedicated tunnel bundle"
    )
    p.add_argument("--release", help="Absolute release directory on the seed")
    p.add_argument("--release-sha256", help="Expected SHA-256 of the selected release manifest")
    p.add_argument("--ingress", help="Absolute primary-only ingress bundle directory on the seed")
    p.add_argument("--market", help="Sealed stock market and champion checkpoint on the enrolled seed")
    p.add_argument("--broker-profile",help="Vendor settings bundle for a node with its own provisioned broker credentials")
    p.add_argument("--journals", nargs="+", help="Sealed operating history on the enrolled seed")
    p.add_argument("--ops-peer", help="Optional existing private Ops peer endpoint")
    p.add_argument(
        "--application-credentials-from",
        metavar="SEED",
        help="Re-encrypt this backend's declared service credentials",
    )
    p.add_argument(
        "--commissioned-broker",
        action="store_true",
        help="Record an already commissioned and broker-verified node as the finance fallback",
    )
    args = p.parse_args()
    if args.replay_swap_gib is not None and not 1 <= args.replay_swap_gib <= 128:
        p.error("--replay-swap-gib must be between 1 and 128")
    if args.git_access:
        return git_access(args.host, args.git_access)
    if args.application_credentials_from:
        return service_credentials(args.application_credentials_from, args.host)
    if args.commissioned_broker:
        client = Path.home() / ".config/backend-fleet/client.json"
        with client.with_suffix(".lock").open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            profile = json.loads(client.read_bytes())
            owner = remote(args.host, "cat", "/run/backend-fleet/broker-owner", capture=True).decode().strip()
            if profile["nodes"].get(owner, {}).get("ssh") != args.host:
                raise SystemExit("The broker receipt does not match this enrolled SSH route")
            profile["commissioned_broker"] = owner
            atomic(client, json.dumps(profile, sort_keys=True).encode(), 0o600)
        print("Verified the commissioned broker route on", args.host)
        return
    use_mirrors = not any((args.seed, args.release, args.ingress))
    if args.profile.is_file() and not (args.observe or args.adopt or args.membership_only):
        profile = json.loads(args.profile.read_text())
        if use_mirrors and not args.release_sha256:
            args.release_sha256 = profile.get("release_sha256")
        for field in ("seed", "release", "ingress", "market", "journals", "broker_profile"):
            if not getattr(args, field):
                setattr(args, field, profile.get(field))
    if any((args.seed, args.release, args.ingress)) and not all((args.seed, args.release, args.ingress)):
        p.error("Use --seed, --release and --ingress together")
    if args.seed and args.observe:
        p.error("In-place observation does not reinstall existing workloads")
    stage = ".local/share/backend-fleet/stage"
    remote(
        args.host,
        "sh",
        "-c",
        "command -v rsync >/dev/null && command -v python3 >/dev/null && command -v curl >/dev/null && command -v ssh-keygen >/dev/null || { sudo -n apt-get update -qq && sudo -n apt-get install -y rsync python3 curl ca-certificates openssh-client; }",
    )
    remote(args.host, "mkdir", "-p", "-m", "700", stage)
    subprocess.run(
        ["rsync", "-a", "--exclude=__pycache__", str(BASE) + "/", f"{args.host}:{stage}/"], check=True
    )
    saved = remote(args.host, "sh", "-c", 'exec sudo -n python3 "$1" settings "$SSH_CONNECTION"',
                   "fleet-settings", stage + "/node.py", capture=True)
    for field, value in json.loads(saved).items():
        if getattr(args, field) is None:
            setattr(args, field, value)
    if not args.ssh_host:
        p.error("Supply --ssh-host with the new node's address reachable by fleet peers")
    client = Path.home() / ".config/backend-fleet/client.json"
    if client.is_file() and json.loads(client.read_text())["registry"] != args.registry:
        p.error("The existing client profile uses a different registry")
    native = (
        remote(
            args.host,
            "sh",
            "-c",
            'if [ -x "$HOME/Desktop/kotlin/backend/server/build/install/server/bin/server" ] && ! sudo -n test -f /var/lib/backend-fleet/staged.json; then echo native; fi',
            capture=True,
        ).strip()
        == b"native"
    )
    if native and not (args.membership_only or args.observe):
        args.adopt = True
    if not (args.seed or args.observe or args.membership_only or args.adopt):
        p.error("New Ubuntu nodes need --seed/--release/--ingress, or the operator profile")
    running = (
        remote(args.host, "sh", "-c", "systemctl is-active backend.service || true", capture=True).strip()
        == b"active"
    )
    if args.adopt and running:
        args.observe = True
    broker_session = remote(args.host, "sh", "-c",
        "if test -f /run/backend-fleet/broker-session || test -f /run/backend-fleet/funded; then echo yes; fi",
        capture=True).strip() == b"yes"
    if broker_session:
        args.observe = True
    options = [
        "prepare",
        "--name",
        args.name,
        "--ssh-host",
        args.ssh_host,
        "--registry",
        args.registry,
        "--legacy-url",
        args.legacy_url,
        "--socks-port",
        str(args.socks_port),
    ]
    if args.observe:
        options.append("--observe")
    if args.ops_peer:
        options += ["--ops-peer", args.ops_peer]
    raw = remote(args.host, "sudo", "-n", stage + "/enroll", *options, capture=True)
    node = json.loads(raw)
    ticket = api(
        {"registry": args.registry}, "ticket", {**node, "eligible": True}, args.admin_file.read_text().strip()
    )
    remote(args.host, "sudo", "-n", stage + "/enroll", "join", input=(ticket["ticket"] + "\n").encode())
    client.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    with client.with_suffix(".lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        profile = (
            json.loads(client.read_text()) if client.exists() else {"registry": args.registry, "nodes": {}}
        )
        if profile["registry"] != args.registry:
            raise SystemExit("The existing client profile uses a different registry")
        profile["nodes"][node["id"]] = {"name": node["name"], "ssh": args.host}
        atomic(client, json.dumps(profile, sort_keys=True).encode(), 0o600)
    print(f"Enrolled {node['name']} ({node['id']})", flush=True)
    if args.replay_swap_gib is not None:
        remote(args.host, "sudo", "-n", stage + "/enroll", "replay-swap", str(args.replay_swap_gib), "--compressed")
    if broker_session or args.adopt:
        remote(args.host, "sudo", "-n", stage + "/enroll", "configure-installed")
    if broker_session:
        report = json.loads(remote(args.host, "sudo", "-n", stage + "/enroll", "audit", capture=True))
        print(f"Verified membership and inventoried {len(report['units'])} installed units. "
              "This node has a commissioned broker session.", flush=True)
        return
    election = "standby" if args.hold else "eligible"
    if args.adopt:
        report = json.loads(remote(args.host, "sudo", "-n", stage + "/enroll", "adopt", capture=True))
        print(
            f"Reused {len(report['packages'])} packages, {len(report['units'])} units and {len(report['sources'])} checkouts."
        )
        if not args.observe:
            remote(args.host, "sudo", "-n", stage + "/enroll", "activate", election)
        return
    if args.seed:
        mirrors = profile["nodes"] if use_mirrors and not (args.market or args.journals or args.broker_profile) else {}
        args.seed, raw = seed_manifest(args.seed, args.release, args.ingress, args.release_sha256, mirrors)
        manifest = json.loads(raw)
        expected = hashlib.sha256(raw).hexdigest()
        home = remote(args.host, "sh", "-c", 'printf %s "$HOME"', capture=True).decode()
        rel = home + "/.local/share/backend-fleet/releases/" + Path(args.release).name
        try:
            report = json.loads(remote(args.host, "sudo", "-n", stage + "/enroll", "audit", capture=True))
        except subprocess.CalledProcessError:
            report = {}
        if running:
            if report.get("release_sha256") != expected or report.get("configuration_drift"):
                raise SystemExit(
                    "The serving node needs a release update. Switch ownership before updating it."
                )
            print("Verified the serving installation in place.")
            return
        remote(args.host, "sudo", "-n", stage + "/enroll", "activate", "standby", "--if-idle")
        if report.get("release_sha256") == expected and not report.get("configuration_drift"):
            print(
                f"Verified existing release. Reused {len(report['packages'])} packages, {len(report['units'])} units and {len(report['sources'])} checkouts."
            )
            if manifest.get("private_system_files"):
                service_credentials(args.seed, args.host, manifest["private_system_files"])
            finish_release(args, stage, rel, home)
            remote(args.host, "sudo", "-n", stage + "/enroll", "activate", election)
            return
        repos = [r["github"] for r in manifest["repos"].values() if r.get("github")]
        if not all(re.fullmatch(r"[\w.-]+/[\w.-]+", r) for r in repos):
            raise ValueError("Invalid GitHub repository in release")
        git_access(args.host, repos)
        remote(args.host, "sudo", "-n", stage + "/enroll", "packages")
        remote(args.host, "sudo", "-n", stage + "/enroll", "logs-packages")
        tunnel = home + "/.local/share/backend-fleet/ingress"
        cache = remote(
            args.host,
            "sh",
            "-c",
            'if [ -f "$1/release.json" ]; then sha256sum "$1/release.json"; fi',
            "fleet-release",
            rel,
            capture=True,
        )
        reuse = cache.decode().split()[:1] == [expected]
        if reuse:
            try:
                remote(args.host, "python3", stage + "/release.py", "check-files", rel)
            except subprocess.CalledProcessError:
                reuse = False
        if not reuse:
            copy_seed(args.seed, args.release, args.host, rel)
            if remote(args.host, "sha256sum", rel + "/release.json", capture=True).decode().split()[0] != expected:
                raise ValueError("Transferred release manifest differs from the selected seed")
        copy_seed(args.seed, args.ingress, args.host, tunnel)
        remote(args.host, "sudo", "-n", "python3", stage + "/ingress.py", "install", tunnel)
        if manifest.get("private_system_files"):
            service_credentials(args.seed, args.host, manifest["private_system_files"])
        remote(args.host, "sudo", "-n", stage + "/enroll", "install", rel)
        finish_release(args, stage, rel, home)
        remote(args.host, "sudo", "-n", stage + "/enroll", "activate", election)


if __name__ == "__main__":
    main()
