#!/bin/zsh
# Runs the app's own EVO class (com.authrec.gl.Evo) on made-up scenes on this Mac: what it settles
# at for each, how fast it moves, and (with "trace") a pan between scenes over time.
#   tools/evosim/run.sh [trace]            the scenes in EvoSim.java
#   tools/evosim/run.sh white <file.cube>  how a LUT renders a grey ramp, and where it goes white
#   tools/evosim/run.sh dump <hist.txt> [file.cube [expects [dehaze]]]
#                                          a scene measured on a phone (adb hook evodump=true, the
#                                          EVOHIST line from logcat): where each strength settles
#   tools/evosim/run.sh level [trace]      the brightness over a lens change (LevelSim.java)
#   tools/evosim/run.sh af [trace]         whether a lens focuses by itself (AfSim.java)
#   tools/evosim/run.sh ae [trace]         the app's own auto exposure on such a lens (AeSim.java)
#   tools/evosim/run.sh tap <dir>          when a tapped spot lets go of the focus, on real clips (TapSim.java)
#   tools/evosim/run.sh tapaf              the search for focus on a tapped spot, in noise (TapAfSim.java)
#   tools/evosim/run.sh lens               what lenses are called and which the zoom goes to (LensSim.java)
#   tools/evosim/run.sh update             which releases "Check for updates" offers (UpdateSim.java)
# Needs Android Studio's JDK; builds the Kotlin first (the classes Gradle leaves in app/build).
R=${0:a:h:h:h}
export JAVA_HOME="${JAVA_HOME:-/Applications/Android Studio.app/Contents/jbr/Contents/Home}"
(cd $R && ./gradlew -q compileDebugKotlin 2>&1 | grep -E "^e:|error:" | head)
STDLIB=$(find ~/.gradle/caches/modules-2 -name "kotlin-stdlib-2*.jar" | sort | tail -1)
CP="$R/app/build/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes:$STDLIB"
if [ "$1" = white ]; then "$JAVA_HOME/bin/java" -cp "$CP" ${0:a:h}/WhiteSim.java "$2"
elif [ "$1" = level ]; then "$JAVA_HOME/bin/java" -cp "$CP" ${0:a:h}/LevelSim.java "$@"
elif [ "$1" = af ]; then "$JAVA_HOME/bin/java" -cp "$CP" ${0:a:h}/AfSim.java "$@"
elif [ "$1" = tap ]; then "$JAVA_HOME/bin/java" -cp "$CP" ${0:a:h}/TapSim.java "$@"
elif [ "$1" = lens ]; then "$JAVA_HOME/bin/java" -cp "$CP:$(ls -d ~/Library/Android/sdk/platforms/android-*/android.jar | sort -V | tail -1)" ${0:a:h}/LensSim.java
elif [ "$1" = update ]; then "$JAVA_HOME/bin/java" -cp "$CP" ${0:a:h}/UpdateSim.java
elif [ "$1" = tapaf ]; then "$JAVA_HOME/bin/java" -cp "$CP" ${0:a:h}/TapAfSim.java "$@"
elif [ "$1" = ae ]; then T=$(mktemp -d); "$JAVA_HOME/bin/javac" -cp "$CP" -d $T ${0:a:h}/AeSim.java ${0:a:h}/LevelSim.java && "$JAVA_HOME/bin/java" -cp "$CP:$T" AeSim "$@"; rm -r $T
else "$JAVA_HOME/bin/java" -cp "$CP" ${0:a:h}/EvoSim.java "$@"; fi
