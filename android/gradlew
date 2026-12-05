#!/bin/sh
# Minimal Gradle wrapper launcher (the previously committed script lost its APP_HOME
# resolution, causing ClassNotFoundException: org.gradle.wrapper.GradleWrapperMain).
# Resolves APP_HOME from the script location, then runs the wrapper jar.
APP_HOME=$(cd "$(dirname "$0")" && pwd -P)
exec java -classpath "$APP_HOME/gradle/wrapper/gradle-wrapper.jar" org.gradle.wrapper.GradleWrapperMain "$@"
