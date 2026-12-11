#!/bin/bash
# Publish Jaws to Maven Central through the Central Portal.
#
# The version lives in the poms and is committed, so every release can be reproduced from
# its tag. The flow is:
#
#   mvn org.codehaus.mojo:versions-maven-plugin:2.23.0:set -DnewVersion=1.0.0 -DprocessAllModules=true -DgenerateBackupPoms=false
#   git commit -am "release 1.0.0" && git tag v1.0.0
#   ./deploy.sh                  # ./deploy.sh --dry-run only prints the command
#   mvn org.codehaus.mojo:versions-maven-plugin:2.23.0:set -DnewVersion=1.0.1-SNAPSHOT -DprocessAllModules=true -DgenerateBackupPoms=false
#   git commit -am "next iteration 1.0.1-SNAPSHOT"
#
# Prerequisites:
#   1. ~/.m2/settings.xml holds a <server> with <id>central</id> (Central Portal token)
#   2. gpg is installed, holds the signing key, and that key is published to a keyserver
set -euo pipefail

# Every module except jaws-samples, which never reaches the portal anyway.
MODULES=".,jaws-stream-api,jaws-core,jaws-wire,jaws-wire-proto,jaws-registry-zookeeper,jaws-registry-nacos,jaws-registry-harbor,jaws-extensions,jaws-harbor,jaws-store,jaws-spring-boot,jaws-spring-boot/jaws-spring-boot-starter,jaws-spring-boot/jaws-observability-spring-boot-starter"

VERSION="$(mvn -q -N help:evaluate -Dexpression=project.version -DforceStdout 2>/dev/null | tail -1)"
TAG="v$VERSION"

if [[ "$VERSION" == *SNAPSHOT* ]]; then
    echo "Maven Central rejects SNAPSHOT versions: $VERSION"
    exit 1
fi
if [[ -n "$(git status --porcelain)" ]]; then
    echo "working tree is not clean: commit the release version before deploying"
    exit 1
fi
# rev-list resolves both lightweight and annotated tags to their commit
if [[ "$(git rev-list -n 1 "$TAG" 2>/dev/null || true)" != "$(git rev-parse HEAD)" ]]; then
    echo "HEAD is not tagged $TAG: tag the release commit so the artifacts stay reproducible"
    exit 1
fi

CMD=(mvn clean deploy -Prelease -pl "$MODULES")

if [[ "${1:-}" == "--dry-run" ]]; then
    echo "would publish $VERSION ($TAG) with: ${CMD[*]}"
    exit 0
fi

"${CMD[@]}"
