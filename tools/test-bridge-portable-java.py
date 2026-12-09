"""Run SDK-independent Bridge Java tests with pinned Maven Central dependencies."""
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile
import urllib.error
import urllib.request

MAVEN_CENTRAL_MIRRORS = (
    "https://maven-central.storage-download.googleapis.com/maven2/",
    "https://repo.maven.apache.org/maven2/",
    "https://repo1.maven.org/maven2/",
)
DEPENDENCIES = {
    "junit/junit/4.13.2/junit-4.13.2.jar":
        "8e495b634469d64fb8acfa3495a065cbacc8a0fff55ce1e31007be4c16dc57d3",
    "org/hamcrest/hamcrest-core/1.3/hamcrest-core-1.3.jar":
        "66fdef91e9739348df7a096aa384a5685f4e875584cce89386a7a47251c4d8e9",
    "org/eclipse/jdt/ecj/3.36.0/ecj-3.36.0.jar":
        "a9a969911a55ffd7ad04d3ca4caf4f363b7b80a27701289dba3cc713084080c0",
    "org/eclipse/platform/org.eclipse.core.runtime/3.30.0/org.eclipse.core.runtime-3.30.0.jar":
        "9b74cab502e99af34fb395c1acabdd5800aa2a8a08e146b96476d14c5c7e0e31",
    "org/eclipse/platform/org.eclipse.equinox.common/3.18.200/org.eclipse.equinox.common-3.18.200.jar":
        "5bcf739c4d446e17f775ca5122fc445f3f29c274d4e96cb90aab33d3cdec3844",
    "org/eclipse/platform/org.eclipse.osgi/3.18.600/org.eclipse.osgi-3.18.600.jar":
        "9fa6fcd4ac17aed1f70efd4af6863d7e9c12d51f537fe959ab4dbe26cf823b46",
}
PACKAGE = "com.codepilot1c.core.edt.development.dynamic"
PRODUCT_CLASSES = ("DynamicRule", "DynamicClasspath", "DynamicCheckCompiler", "EcjSourceCompiler")
TEST_CLASSES = ("DynamicClasspathTest", "EcjSourceCompilerTest")


def download(artifact):
    last_error = None
    for mirror in MAVEN_CENTRAL_MIRRORS:
        try:
            request = urllib.request.Request(mirror + artifact, headers={"User-Agent": "EDT-Agent-Bridge-CI"})
            with urllib.request.urlopen(request, timeout=15) as response:
                return response.read(8 * 1024 * 1024)
        except (urllib.error.URLError, TimeoutError) as error:
            last_error = error
            print(f"Dependency request failed at {mirror}: {error}; trying the next mirror", flush=True)
    raise RuntimeError(f"Could not download {artifact} from Maven Central mirrors") from last_error


def download_dependencies(work):
    jars = []
    for artifact, expected in DEPENDENCIES.items():
        data = download(artifact)
        if hashlib.sha256(data).hexdigest() != expected:
            raise RuntimeError(f"SHA-256 mismatch for {artifact}")
        jar = work / Path(artifact).name
        jar.write_bytes(data)
        jars.append(str(jar))
    return jars


def main():
    root = Path(__file__).resolve().parent.parent
    bundle = root / "bundles"
    package_dir = Path(*PACKAGE.split("."))
    product = bundle / "com.codepilot1c.core" / "src" / package_dir
    tests = bundle / "com.codepilot1c.core.tests" / "src" / package_dir
    sources = [product / f"{name}.java" for name in PRODUCT_CLASSES]
    sources.extend(tests / f"{name}.java" for name in TEST_CLASSES)
    java_home = os.environ.get("JAVA_HOME")
    compiler = str(Path(java_home) / "bin" / "javac") if java_home else "javac"
    java = str(Path(java_home) / "bin" / "java") if java_home else "java"
    with tempfile.TemporaryDirectory(prefix="bridge-java-") as directory:
        work = Path(directory)
        jars = download_dependencies(work)
        classes = work / "classes"
        classes.mkdir()
        subprocess.run(
            [compiler, "--release", "17", "-encoding", "UTF-8", "-classpath", os.pathsep.join(jars),
             "-d", str(classes), *map(str, sources)],
            cwd=root, check=True,
        )
        subprocess.run(
            [java, "-Dfile.encoding=windows-1251", "-classpath", os.pathsep.join([str(classes), *jars]),
             "org.junit.runner.JUnitCore", *(f"{PACKAGE}.{name}" for name in TEST_CLASSES)],
            cwd=root, check=True,
        )


if __name__ == "__main__":
    main()
