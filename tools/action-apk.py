#!/usr/bin/env python3
"""Sign the Actions APK locally, then publish it using only the public signature."""

import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import struct
import subprocess
import tempfile
from xml.etree import ElementTree


ROOT = Path(__file__).resolve().parents[1]
REPO = "Android-Modules/simple-tv-home"
WORKFLOW = "build-apk.yml"
CERTIFICATE_SHA256 = "43e774a5f8168f037317218ee761120b47a546eb52434ff5a9592cb0a3069445"
ZIP_END = struct.Struct("<4s4H2IH")
MAX_SIGNATURE_INPUT = 60_000


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def unsigned_apk(run_id, commit):
    if not re.fullmatch(r"[0-9]+", run_id):
        raise ValueError("Enter the numeric Actions build run ID.")
    endpoint = f"repos/{REPO}/actions/runs/{run_id}"
    run = json.loads(subprocess.check_output(["gh", "api", endpoint]))
    if (run["conclusion"] != "success" or run["head_branch"] != "main"
            or run["head_sha"] != commit or run["path"] != f".github/workflows/{WORKFLOW}"):
        raise ValueError("Use a successful unsigned build of the same main commit.")

    manifest = ElementTree.parse(ROOT / "app/AndroidManifest.xml").getroot()
    version = manifest.attrib["{http://schemas.android.com/apk/res/android}versionName"]
    name = f"TVHome-{version}"
    artifacts = json.loads(subprocess.check_output(["gh", "api", f"{endpoint}/artifacts"]))
    candidates = [artifact for artifact in artifacts["artifacts"]
                  if artifact["name"] == f"{name}-unsigned.apk" and not artifact["expired"]]
    if len(candidates) != 1:
        raise ValueError("The unsigned build must contain exactly one current APK artifact.")

    artifact = candidates[0]
    data = subprocess.check_output(["gh", "api", f"repos/{REPO}/actions/artifacts/{artifact['id']}/zip"])
    if artifact["digest"] != f"sha256:{sha256(data)}":
        raise ValueError("The unsigned artifact checksum does not match.")
    return f"{name}.apk", data


def central_directory_offset(apk):
    signature, disk, central_disk, disk_entries, entries, size, offset, comment = ZIP_END.unpack(apk[-ZIP_END.size:])
    if (signature != b"PK\x05\x06" or disk or central_disk or comment
            or disk_entries != entries or offset + size != len(apk) - ZIP_END.size):
        raise ValueError("Unexpected APK ZIP directory layout.")
    return offset


def attach_signature(apk, block):
    if not block.endswith(b"APK Sig Block 42"):
        raise ValueError("Invalid APK signing block.")
    offset = central_directory_offset(apk)
    # The offset in the ZIP end record must include the inserted APK signing block.
    return apk[:offset] + block + apk[offset:-6] + struct.pack("<I", offset + len(block)) + apk[-2:]


def android_tool(name, *args):
    sdk = Path(os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT") or Path.home() / "Library/Android/sdk")
    tools = sdk / "build-tools" / os.getenv("BUILD_TOOLS_VERSION", "36.1.0")
    env = os.environ.copy()
    local_java = Path.home() / ".local/share/mise/installs/java/17"
    if not env.get("JAVA_HOME") and (local_java / "bin/java").is_file():
        env["JAVA_HOME"] = str(local_java)
    return subprocess.check_output([tools / name, *args], env=env, text=True)


def verify(apk):
    output = android_tool("apksigner", "verify", "--print-certs", apk)
    certificates = re.findall(r"^Signer #[0-9]+ certificate SHA-256 digest: (\S+)$", output, re.MULTILINE)
    if certificates != [CERTIFICATE_SHA256]:
        raise ValueError("TV Home APK signing certificate mismatch.")
    android_tool("zipalign", "-c", "-P", "16", "4", apk)


def sign_and_dispatch(run_id):
    key = ROOT / ".signing/tv-home.p12"
    if not key.is_file():
        raise ValueError("The local TV Home signing keystore is required.")
    commit = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    name, unsigned = unsigned_apk(run_id, commit)
    with tempfile.TemporaryDirectory(prefix="tvhome-sign-") as directory:
        source, signed = Path(directory) / "unsigned.apk", Path(directory) / name
        source.write_bytes(unsigned)
        android_tool(
            "apksigner", "sign", "--ks", key, "--ks-key-alias", "tv-home",
            "--ks-pass", "pass:android", "--key-pass", "pass:android",
            "--v1-signing-enabled", "false", "--v2-signing-enabled", "true",
            "--v3-signing-enabled", "true", "--v4-signing-enabled", "false",
            "--alignment-preserved", "true", "--out", signed, source,
        )
        verify(signed)
        signed_data = signed.read_bytes()

    block = signed_data[central_directory_offset(unsigned):central_directory_offset(signed_data)]
    if attach_signature(unsigned, block) != signed_data:
        raise ValueError("Signing changed APK contents outside the signature block.")
    encoded = base64.b64encode(block).decode("ascii")
    if len(encoded) > MAX_SIGNATURE_INPUT:
        raise ValueError("The public APK signing block exceeds the Actions input limit.")
    print(f"Dispatching {name}, signed APK SHA-256 {sha256(signed_data)}", flush=True)
    payload = {"build_run_id": run_id, "signature_block": encoded, "signed_sha256": sha256(signed_data)}
    subprocess.run(["gh", "workflow", "run", WORKFLOW, "--repo", REPO, "--ref", "main", "--json"],
                   input=json.dumps(payload), text=True, check=True)


def publish():
    encoded = os.environ["APK_SIGNATURE_BLOCK"]
    if len(encoded) > MAX_SIGNATURE_INPUT:
        raise ValueError("The public APK signing block exceeds the Actions input limit.")
    block = base64.b64decode(encoded, validate=True)
    name, unsigned = unsigned_apk(os.environ["APK_BUILD_RUN_ID"], os.environ["GITHUB_SHA"])
    signed = attach_signature(unsigned, block)
    if sha256(signed) != os.environ["APK_SIGNED_SHA256"]:
        raise ValueError("The signed APK checksum does not match the local copy.")
    apk = Path("build") / name
    apk.parent.mkdir(exist_ok=True)
    apk.write_bytes(signed)
    verify(apk)
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
        output.write(f"apk={apk}\n")
    print(f"Verified {apk} with the TV Home update certificate.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("sign").add_argument("build_run_id")
    commands.add_parser("publish")
    args = parser.parse_args()
    try:
        if args.command == "sign":
            sign_and_dispatch(args.build_run_id)
        else:
            publish()
    except (OSError, ValueError, struct.error, subprocess.CalledProcessError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
