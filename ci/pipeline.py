"""Run the same containerized Android checks locally and in GitHub Actions.

    dagger run python ci/pipeline.py --output dist

Requires the matching dagger-io in ci/requirements.txt and a Docker engine.
No Dagger Cloud account/token is required. No repository credentials enter containers.
"""
import argparse
import asyncio
import os
import socket
import sys
from pathlib import Path
from urllib.parse import urlparse

import dagger

KVM_CHECK = r'''
set -eu
if [ "$(uname -m)" != x86_64 ]; then
    echo 'Android 16 native tests require a Linux x86_64 Docker engine with KVM.' >&2
    exit 1
fi
if [ ! -c /dev/kvm ] && [ -d /sys/module/kvm ]; then mknod /dev/kvm c 10 232; fi
if [ ! -c /dev/kvm ] || ! (exec 3<>/dev/kvm); then
    echo 'KVM is unavailable to this Docker engine. Full Android 16 tests require KVM.' >&2
    echo 'Use --build-only for local JVM tests/lint/APKs, or run the full command on a KVM-enabled Linux host.' >&2
    exit 1
fi
printf 'KVM device available for local Android 16 tests\n'
'''


# Always export reports and the exit code, including when Gradle fails.
BUILD = r'''
set -e
source /ci/java-network.sh
mkdir -p /out/reports
if [ -n "${ANDROID_KEYSTORE_BASE64:-}" ]; then
    printf '%s' "$ANDROID_KEYSTORE_BASE64" | base64 -d > /tmp/release.jks
    export ANDROID_KEYSTORE_FILE=/tmp/release.jks
fi
set +e
./gradlew --no-daemon --build-cache --console plain testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest 2>&1 | tee /out/build.log
result=${PIPESTATUS[0]}
if [ -d app/build/reports ]; then cp -R app/build/reports/. /out/reports/; fi
if [ -d app/build/test-results ]; then cp -R app/build/test-results /out/reports/; fi
if [ "$result" -eq 0 ]; then
    cp app/build/outputs/apk/debug/app-debug.apk /out/ai-pipelines-debug.apk || exit 1
    cp app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk /out/ai-pipelines-androidTest.apk || exit 1
    cd /out
    sha256sum ./*.apk > SHA256SUMS
fi
printf '%s\n' "$result" > /out/exit-code
'''


async def build(output: str, build_only: bool, gradle_cache: Path | None, save_gradle_cache: bool) -> None:
    root = Path(__file__).resolve().parent.parent
    network = {name: os.environ.get(name) or os.environ.get(name.lower())
               for name in ("HTTP_PROXY", "HTTPS_PROXY", "NO_PROXY")}
    for name in ("HTTP_PROXY", "HTTPS_PROXY"):
        if network[name]:
            proxy = urlparse(network[name])
            if proxy.username or proxy.password:
                raise ValueError("Authenticated Java proxies need a separately configured authenticator")
            # Host-only aliases (for example a managed workspace's 'proxy')
            # are not necessarily in Dagger's DNS. HTTP proxies can use the
            # host-resolved IP without changing the destination TLS identity.
            if proxy.scheme == "http" and proxy.hostname:
                address = socket.gethostbyname(proxy.hostname)
                network[name] = proxy._replace(netloc=f"{address}:{proxy.port or 80}").geturl()
    async with dagger.Connection(dagger.Config(log_output=sys.stderr)) as client:
        if not build_only:
            await (client.container().from_("alpine:3.22")
                .with_exec(["sh", "-c", KVM_CHECK], insecure_root_capabilities=True)
                .stdout())
        source = client.host().directory(str(root), exclude=[
            ".git", ".gradle", ".kotlin", "**/build", "dist", ".venv", "**/__pycache__",
            "local.properties", "**/*.jks", "**/*.keystore",
        ])
        # Keep SDK/toolchain inputs independent of application/docs changes.
        context = (client.directory()
            .with_file("Dockerfile", client.host().file(str(root / "ci/Dockerfile")))
            .with_new_file("Dockerfile.dockerignore", contents=""))
        base = context.docker_build(platform=dagger.Platform("linux/amd64"), build_args=[
            dagger.BuildArg(name=name, value=value) for name, value in network.items() if value
        ])
        for name, value in network.items():
            if value:
                base = base.with_secret_variable(name, client.set_secret(f"ci-{name.lower()}", value))
        base = (base
            .with_file("/ci/java-network.sh", client.host().file(str(root / "ci/java-network.sh")))
            .with_file("/ci/sdk-setup.sh", client.host().file(str(root / "ci/sdk-setup.sh")))
            .with_env_variable("PATH", "/opt/java/openjdk/bin:/opt/android-sdk/platform-tools:/opt/android-sdk/emulator:/opt/android-sdk/cmdline-tools/latest/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
            .with_exec(["bash", "/ci/sdk-setup.sh", "build" if build_only else "emulator"]))
        # Stable signing key + per-run version (see .github/workflows/android.yml). Secrets never enter the image or logs.
        for name in ("ANDROID_KEYSTORE_BASE64", "ANDROID_KEYSTORE_PASSWORD", "ANDROID_KEY_ALIAS", "ANDROID_KEY_PASSWORD"):
            if os.environ.get(name):
                base = base.with_secret_variable(name, client.set_secret(f"ci-{name.lower()}", os.environ[name]))
        for name in ("VERSION_CODE", "VERSION_NAME"):
            if os.environ.get(name):
                base = base.with_env_variable(name, os.environ[name])
        gradle_downloads = ("wrapper/dists", "caches/modules-2")
        if gradle_cache is None:
            base = base.with_mounted_cache("/root/.gradle", client.cache_volume("ai-pipelines-gradle-v1"))
        else:
            for path in gradle_downloads:
                host_path = gradle_cache / path
                host_path.mkdir(parents=True, exist_ok=True)
                base = base.with_mounted_directory(f"/root/.gradle/{path}", client.host().directory(str(host_path)))

        checked = (base
            .with_directory("/src", source)
            .with_workdir("/src")
            .with_exec(["bash", "-c", BUILD]))
        await checked.directory("/out").export(output)
        code = int((await checked.file("/out/exit-code").contents()).strip())
        if code:
            raise RuntimeError(f"Android checks failed (exit {code}); see {output}/build.log and reports")
        if gradle_cache is not None and save_gradle_cache:
            downloads = client.directory()
            for path in gradle_downloads:
                downloads = downloads.with_directory(
                    path, checked.directory(f"/root/.gradle/{path}"), exclude=["**/*.lock", "**/gc.properties"]
                )
            await downloads.export(str(gradle_cache))
        if not build_only:
            # Only the emulator/preflight use extra capabilities for KVM.
            checked = checked.with_exec(["bash", "ci/emulator.sh"],
                insecure_root_capabilities=True, expect=dagger.ReturnType.ANY)
            await checked.directory("/out").export(output)
            code = int((await checked.file("/out/emulator-exit-code").contents()).strip())
            if code:
                raise RuntimeError(f"Android 16 instrumentation failed (exit {code}); see {output}/emulator.log and instrumentation.txt")
    print(f"Verified APKs and reports exported to {output}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", default="dist")
    parser.add_argument("--build-only", action="store_true", help="Skip emulator tests (never used for release CI)")
    parser.add_argument("--gradle-cache", type=Path, help="Host directory for cross-run Gradle downloads")
    parser.add_argument("--save-gradle-cache", action="store_true", help="Export Gradle downloads to --gradle-cache")
    args = parser.parse_args()
    if args.save_gradle_cache and args.gradle_cache is None:
        parser.error("--save-gradle-cache requires --gradle-cache")
    asyncio.run(build(args.output, args.build_only, args.gradle_cache, args.save_gradle_cache))
