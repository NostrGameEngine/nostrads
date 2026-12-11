#!/usr/bin/env python3
"""Extend Gradle verification for the exact internal releases selected by the catalog."""

import argparse
import hashlib
import re
import tomllib
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET
from pathlib import Path


CENTRAL = "https://repo.maven.apache.org/maven2"
STAGING = "https://maven.ngengine.org/staging"
MAX_BYTES = 64 * 1024 * 1024
SCHEMA = "https://schema.gradle.org/dependency-verification"
POM_NS = {"m": "http://maven.apache.org/POM/4.0.0"}
INTERNAL_LIBRARIES = {
    "nge-platform-common", "nge-platform-json-lib", "nge-platform-jvm", "nge-platform-teavm",
    "nostr4j", "bolt11", "bech32", "lnurl4j", "saferalloc",
}


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


opener = urllib.request.build_opener(NoRedirect())


def fetch(repositories, artifact, version, extension):
    if (artifact not in INTERNAL_LIBRARIES or not re.fullmatch(r"[0-9][0-9A-Za-z]*(?:[.-][0-9A-Za-z]+)*", version)
            or re.search(r"(?i)-(?:snapshot|rc)(?:[.\-]|$)|-\d{8}\.\d{6}-\d+$", version)):
        raise ValueError(f"{artifact}:{version} is not an allowed stable NGE coordinate")
    name = f"{artifact}-{version}.{extension}"
    for repository in repositories:
        url = f"{repository}/org/ngengine/{artifact}/{version}/{name}"
        try:
            request = urllib.request.Request(url, headers={"User-Agent": "NGE-Release-Checksum/1.0"})
            with opener.open(request, timeout=30) as response:
                data = response.read(MAX_BYTES + 1)
            if len(data) > MAX_BYTES:
                raise ValueError(f"{name} exceeds the verification file size limit")
            return name, data, repository
        except urllib.error.HTTPError as error:
            if error.code != 404:
                raise RuntimeError(f"Could not verify {url}: HTTP {error.code}") from error
    return None


def update(mode, root):
    repositories = (STAGING, CENTRAL) if mode == "candidate" else (CENTRAL,)
    versions = tomllib.loads((root / "libs.versions.toml").read_text())["versions"]
    pending = {
        ("nge-platform-common", versions["ngePlatform"]), ("nge-platform-jvm", versions["ngePlatform"]),
        ("nge-platform-json-lib", versions["ngePlatform"]), ("nostr4j", versions["nostr4j"]),
    }
    if mode == "release":
        teavm = versions["ngePlatformTeaVM"]
        if not re.search(r"-\d{8}\.\d{6}-\d+$", teavm):
            pending.add(("nge-platform-teavm", teavm))

    metadata = root / "verification-metadata.xml"
    ET.register_namespace("", SCHEMA)
    ET.register_namespace("xsi", "http://www.w3.org/2001/XMLSchema-instance")
    tree = ET.parse(metadata)
    namespace = "{" + SCHEMA + "}"
    components = tree.getroot().find(namespace + "components")
    done = set()
    while pending:
        artifact, version = min(pending)
        pending.remove((artifact, version))
        done.add((artifact, version))
        already_known = next((c for c in components if c.attrib == {
            "group": "org.ngengine", "name": artifact, "version": version,
        }), None)
        component = already_known if already_known is not None else ET.SubElement(components, namespace + "component",
                       group="org.ngengine", name=artifact, version=version)
        for extension in ("pom", "jar", "module"):
            result = fetch(repositories, artifact, version, extension)
            if not result:
                if extension == "module":
                    continue
                raise ValueError(f"No {extension} found for {artifact}:{version}")
            name, data, origin = result
            checksum = hashlib.sha256(data).hexdigest()
            entry = next((a for a in component if a.get("name") == name), None)
            if entry is not None:
                if checksum not in {digest.get("value") for digest in entry.findall(namespace + "sha256")}:
                    raise ValueError(f"{name} does not match the existing verification metadata")
            else:
                entry = ET.SubElement(component, namespace + "artifact", name=name)
                ET.SubElement(entry, namespace + "sha256", value=checksum, origin=origin)
            if extension == "pom":
                model = ET.fromstring(data)
                for dep in model.findall("./m:dependencies/m:dependency", POM_NS):
                    name = dep.findtext("m:artifactId", namespaces=POM_NS)
                    if dep.findtext("m:groupId", namespaces=POM_NS) != "org.ngengine" or name not in INTERNAL_LIBRARIES:
                        continue
                    selected = dep.findtext("m:version", namespaces=POM_NS)
                    if selected and (name, selected) not in done:
                        pending.add((name, selected))
    ET.indent(tree, space="   ")
    tree.write(metadata, encoding="utf-8", xml_declaration=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=["candidate", "release"])
    args = parser.parse_args()
    update(args.mode, Path(__file__).resolve().parent)
