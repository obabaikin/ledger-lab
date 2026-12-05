#!/bin/sh
# Prints the modules whose image for a commit (named by module-tag.sh) is not in the registry yet.
# Usage: IMAGE_REPOSITORY=ghcr.io/<owner>/<repo> MODULES="<module> ..." infra/ci/missing-images.sh [<commit>];
# prints "<module> <tag>" per missing one.
# Exits 1 when the registry cannot be read: only "not found" means missing.
set -eu

HERE="$(cd "$(dirname "$0")" && pwd)"
USAGE="usage: IMAGE_REPOSITORY=<registry/owner/repo> MODULES=\"<module> ...\" $0 [<commit>]"

if [ -z "${IMAGE_REPOSITORY:-}" ] || [ -z "${MODULES:-}" ] || [ $# -gt 1 ]; then
  echo "$USAGE" >&2
  exit 2
fi
commit="${1:-HEAD}"
NOT_FOUND_ANSWER="not found"

for module in $MODULES; do
  tag=$("$HERE/module-tag.sh" "$module" "$commit")
  image="$IMAGE_REPOSITORY/$module:$tag"
  if ! answer=$(docker buildx imagetools inspect "$image" 2>&1 >/dev/null); then
    case "$answer" in
      *"$NOT_FOUND_ANSWER"*) echo "$module $tag" ;;
      *) echo "cannot read $image from the registry: $answer" >&2; exit 1 ;;
    esac
  fi
done
