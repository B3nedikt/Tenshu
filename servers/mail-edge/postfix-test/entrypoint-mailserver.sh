#!/bin/sh
# :mail-server in development mode (a registration needs no commerce token), over SQLite in the
# container, so stopping and starting it keeps its registry.
exec java -XX:-CreateCoredumpOnCrash -Xmx512m -jar /opt/tenshu/mail-server-all.jar
