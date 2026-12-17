"""Run from any directory with JAVA_HOME and KOTLIN_LIB pointing to the build tools."""
import os
from pathlib import Path
import subprocess
import tempfile

root = Path(__file__).resolve().parents[2]
deps = root / "build/front-jvm"
src = root / "src/main/kotlin/cn/astriafr/acobattery"
java = Path(os.environ["JAVA_HOME"]) / "bin/java"
lib = Path(os.environ["KOTLIN_LIB"])
jars = [lib / "kotlin-stdlib-2.3.21.jar", deps / "sqlite-jdbc-3.49.1.0.jar",
        deps / "android-json-0.0.20131108.vaadin1.jar"]
for jar in jars:
    if not jar.exists():
        raise SystemExit(f"Missing {jar}. See tests/README.md")
files = [src / name for name in ("FrontStore.kt", "ReadingRules.kt", "RecordSummaryValues.kt", "CurveTrace.kt", "ExtremaLayout.kt", "ImportStream.kt",
                                  "UsagePeriod.kt", "BarPager.kt", "CoolingTables.kt", "CapacityPreset.kt", "RecordRetentionClient.kt", "HomeCache.kt")]
files += [root / "tests/FrontStoreTest.kt", root / "tests/ReadingRulesTest.kt"]
files += sorted(Path(__file__).parent.glob("*.kt"))

with tempfile.TemporaryDirectory(dir=deps) as folder:
    work = Path(folder)
    trace = work / "trace.json"
    subprocess.run(["node", root / "tests/frontend-import-test.cjs", "--fixture", trace], check=True)
    (work / "cooling.json").write_bytes((root / "tests/front-jvm/cooling.json").read_bytes())
    cp = os.pathsep.join(map(str, jars))
    subprocess.run([java, "-cp", lib / "*", "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
                    "-no-stdlib", "-no-reflect", "-cp", cp, "-d", work, *files], check=True)
    for main in ("ReadingRulesTestKt", "CurveTraceTestKt", "MigrationTestKt", "PagerTestKt", "CapacityPresetTestKt", "RetentionClientTestKt"):
        subprocess.run([java, "-cp", cp + os.pathsep + folder,
                        "cn.astriafr.acobattery." + main, work, trace], check=True)
