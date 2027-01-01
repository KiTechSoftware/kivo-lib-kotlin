"""Build a Maven Central bundle from the staged Gradle publication."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import time
import urllib.parse
import urllib.request
import zipfile

parser = argparse.ArgumentParser()
parser.add_argument("artifact")
parser.add_argument("version")
parser.add_argument("--upload", action="store_true")
args = parser.parse_args()
repository = Path("build/staging-repo")
directory = repository / "com/kitechsoftware" / args.artifact / args.version
files = sorted(p for p in directory.iterdir() if p.is_file()
               and p.suffix not in (".md5", ".sha1", ".sha256", ".sha512"))
artifacts = [p for p in files if p.suffix != ".asc"]
if not artifacts or not any(p.suffix == ".pom" for p in artifacts):
    raise SystemExit("Missing staged Maven publication")
if not any(p.name.endswith("-sources.jar") for p in artifacts) or not any(p.name.endswith("-javadoc.jar") for p in artifacts):
    raise SystemExit("Missing sources or javadoc jar")
for p in artifacts:
    if not Path(str(p) + ".asc").is_file():
        raise SystemExit(f"Missing signature for {p.name}")
bundle = Path("build/central-bundle.zip")
with zipfile.ZipFile(bundle, "w", zipfile.ZIP_DEFLATED) as archive:
    for p in files:
        name = p.relative_to(repository).as_posix()
        archive.write(p, name)
        if p.suffix != ".asc":
            for algorithm in ("md5", "sha1", "sha256", "sha512"):
                archive.writestr(name + "." + algorithm, hashlib.new(algorithm, p.read_bytes()).hexdigest())
print("Created", bundle)
if args.upload:
    token = os.environ["CENTRAL_TOKEN"]
    result = subprocess.check_output([
        "curl", "--fail-with-body", "--silent", "--show-error", "-X", "POST",
        "-H", "Authorization: Bearer " + token, "-F", "bundle=@" + str(bundle),
        "https://central.sonatype.com/api/v1/publisher/upload?publishingType=AUTOMATIC",
    ], text=True).strip()
    for _ in range(90):
        request = urllib.request.Request(
            "https://central.sonatype.com/api/v1/publisher/status?" + urllib.parse.urlencode({"id": result}),
            method="POST", headers={"Authorization": "Bearer " + token})
        with urllib.request.urlopen(request) as response:
            state = json.load(response)["deploymentState"]
        if state == "PUBLISHED":
            print("Maven Central publication completed")
            break
        if state == "FAILED":
            raise SystemExit("Maven Central rejected the deployment " + result)
        time.sleep(10)
    else:
        raise SystemExit("Timed out waiting for deployment " + result)
