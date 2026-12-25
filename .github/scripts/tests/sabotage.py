#!/usr/bin/env python3
"""Break each claimed behaviour of the nightly reporter, confirm a check goes red, restore.

Every mutation rewrites a copy in a scratch directory and never the file in the working tree, so a run that
dies halfway through leaves nothing behind to repair. That is what makes this safe to run in CI and safe to
interrupt locally.

Three safeguards the repo's PR rules require, because a sabotage harness that lies is worse than none:

  * the anchor must match exactly once. A patch that matches twice is aimed at the wrong site, and one
    that matches zero times silently tests nothing
  * the patched file must still compile. A patch that breaks the parse would make the harness fail for
    the wrong reason, or in the collector's case fail to run at all and be scored as "not caught"
  * the file is restored from the pristine copy every time, pass or fail

Prints a table in the format the PR body wants: a high number in the right column is the good outcome.
"""

from __future__ import annotations

import os
import py_compile
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

try:
    import yaml
except ImportError:  # pragma: no cover - the message is the point
    # A traceback with no verdict is the one outcome this harness rules out: zero FAIL lines reads exactly
    # like zero failures. CI has PyYAML on the image and asserts it in the job; a bench that does not says so
    # here, in one line, with the way to fix it.
    print("This harness needs PyYAML to read the workflow files: python3 -m pip install pyyaml")
    raise SystemExit(2)

HERE = Path(__file__).resolve().parent
# Not `os.environ.get("NIGHTLY_SDK", HERE.parents[2])`: a default argument is evaluated eagerly, so the
# fallback would raise IndexError for a copy of this file sitting fewer than three directories deep even
# when the override is set, which is the one situation the override exists for.
_sdk = os.environ.get("NIGHTLY_SDK")
SDK = Path(_sdk) if _sdk else HERE.parents[2]
VERIFY = HERE / "verify.py"

# COLLECTOR and POSTER are the copies the mutations rewrite. SOURCE maps each one back to the file in the
# working tree, which is opened for reading only: it supplies every anchor, and it is what each copy is
# restored from. Nothing here ever writes into the repository.
WORK = Path(tempfile.mkdtemp(prefix="nightly-sabotage-"))
COLLECTOR = WORK / "nightly_report.py"
POSTER = WORK / "nightly_slack.py"
# The archive a nightly test job hands to `verdict`.
PACK = WORK / "pack_results.sh"
# The live workflows are mutated too, because what keeps a client credential out of the emulator step and out
# of a fork's reach is how those files are written. A copy each, in the same scratch directory, so the same
# guarantee holds: nothing here writes into the repository.
WORKFLOW_DIR = WORK / "workflows"
WORKFLOW_DIR.mkdir(exist_ok=True)
LIVE_FLOWS = WORKFLOW_DIR / "live-flows.yml"
LIVE_QA = WORKFLOW_DIR / "live-qa.yml"
LIVE_SANDBOX = WORKFLOW_DIR / "live-sandbox.yml"
# The harness workflow, for its path filter alone: a check that never runs on the file it guards is not
# a check, and the filter is what decides.
SCRIPTS = WORKFLOW_DIR / "scripts.yml"
# The nightly: its liveness owner, its module list, and where the emulator action may run.
NIGHTLY = WORKFLOW_DIR / "nightly.yml"
# The card reader mirror, whose two jobs are the only thing keeping the credential that writes the artifact
# origin out of a run that publishes nothing. Every mutation below widens that back, and none of them looks
# like more than a tidy-up in a diff.
MIRROR = WORKFLOW_DIR / "card-reader-mirror.yml"
# What proposes a new reader version. Each mutation below hands one job the other's authority.
PROPOSE = WORKFLOW_DIR / "card-reader-propose.yml"
# The mirror script, whose --propose writes into a list of blocks that are permanent once published.
MIRROR_SCRIPT = WORK / "mirror_card_reader.py"

# The QA snapshot, whose channel, trigger and identifier are each green while wrong: a tree at the wrong
# prefix uploads, a shared coordinate publishes, and a stamp that stops sorting still builds.
QA = WORKFLOW_DIR / "qa-snapshot.yml"
# The release, where a key is written once. Every mutation below is a run that would publish something
# that can never be replaced, or publish it with nobody having looked.
RELEASE = WORKFLOW_DIR / "release.yml"

# The uploader. Its branches decide whether a key already at the origin is accepted, and every wrong
# answer is a publish that reports success.
PUBLISHER = WORK / "publish_staging.py"

# Per-pull-request CI, for the card reader credential alone. :taptopay resolves the reader from a
# credentialed repository, and this file keeps that credential out of the job the third-party emulator
# action runs in. The mutations below put it back, each as something that reads like a convenience.
CI = WORKFLOW_DIR / "ci.yml"

# The signature gate, in a workflow of its own on the pull request: the mutations below remove its
# step and each of its commands, echo them, and reorder them, each into a gate that reports green
# while the record goes unchecked.
PUBLIC_SURFACE = WORKFLOW_DIR / "public-surface.yml"

# The rule that main takes pull requests from release, hotfix and Dependabot branches only. Each mutation
# below is a pull request into main that the job lets through, or one it refuses that it should not.
SOURCE_BRANCH = WORKFLOW_DIR / "source-branch.yml"

# The nightly's Slack post, on `workflow_run` from main's copy, which is what owns the liveness alarm.
NIGHTLY_REPORT = WORKFLOW_DIR / "nightly-report.yml"

# The analysis, on `workflow_run` from main's copy, holding SONAR_TOKEN.
SONAR = WORKFLOW_DIR / "sonar.yml"

# The sample app's invocation, quoted in two mutations below. One spelling, because a mutation whose anchor
# no longer matches the file reports itself invalid rather than caught, and two copies drift apart silently.
WALKTHROUGH_COMMAND = (
    "            ./gradlew :example:connectedCardNotPresentDebugAndroidTest "
    "-Ppayabli.sampleWalkthrough=true -Ppayabli.demo.prefill=true"
)
# The nightly's instrumented module list, quoted by four mutations below. One spelling, for the reason the
# walkthrough command has one: an anchor that no longer matches reports itself invalid rather than caught.
INSTRUMENTED_MODULES_LINE = "          INSTRUMENTED_MODULES: core,payin"
# Spans of release.yml for the rows that remove or reorder whole steps. Written out rather than built
# from the file, so W15 can read each one and report it the moment the workflow moves under it.
RELEASE_KEEP_TREE = (
    '      # Kept for as long as GitHub allows. A rebuild produces different bytes, so this tree is the only\n'
    '      # one a half-finished upload can be completed from, by re-running the failed job.\n'
    '      - uses: actions/upload-artifact@PIN\n'
    '        with:\n'
    '          name: staging-repo\n'
    '          path: build/staging-repo\n'
    '          if-no-files-found: error\n'
    '          retention-days: 90\n'
    '\n'
)
RELEASE_SUBJECT_THEN_TAG = (
    "      # The same check as qa-snapshot.yml, in the release environment's form.\n"
    '      - name: Check the OIDC subject the trust policies expect\n'
    '        env:\n'
    '          EXPECTED: repo:payabli@139794672/sdk-android@1311286517:environment:release\n'
    '        run: |\n'
    '          claims=$(curl -sSf -H "Authorization: bearer $ACTIONS_ID_TOKEN_REQUEST_TOKEN" \\\n'
    '            "$ACTIONS_ID_TOKEN_REQUEST_URL&audience=sts.amazonaws.com" |\n'
    '            python3 -c \'import base64,json,sys; t=json.load(sys.stdin)["value"].split(".")[1]; print(base64.urlsafe_b64decode(t + "=" * (-len(t) % 4)).decode())\')\n'
    '          sub=$(printf \'%s\' "$claims" | python3 -c \'import json,sys; print(json.load(sys.stdin)["sub"])\')\n'
    '          echo "subject presented: $sub"\n'
    '          if [ "$sub" != "$EXPECTED" ]; then\n'
    '            echo "::error::this run presents \'$sub\', and the release role grants \'$EXPECTED\'."\n'
    '            echo "::error::GitHub\'s immutable subject claim setting for this repository may have moved."\n'
    '            echo "::error::The trust policies are Terraform in payabli/infrastructure, frontend/cdn/oidc.tf."\n'
    '            exit 1\n'
    '          fi\n'
    '\n'
    '      # For the uploader, and the tags and main the steps below read. Named by SHA: a branch ref makes the\n'
    '      # checkout pin origin/main back to the dispatch-time commit when main has moved since, and the checks\n'
    '      # below need main as it is now.\n'
    '      - uses: actions/checkout@PIN\n'
    '        with:\n'
    '          ref: ${{ github.sha }}\n'
    '          fetch-depth: 0\n'
    '          persist-credentials: false\n'
    '\n'
    '      # Again here, where the tag is created: a release cut while this one waited for approval may have\n'
    '      # tagged a newer version since the check ran.\n'
    '      - name: Check the version is not below the newest release\n'
    '        env:\n'
    '          VERSION: ${{ needs.check.outputs.version }}\n'
    '        run: |\n'
    "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
    '          newest=$(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p" | sort -V | tail -n 1)\n'
    '          if [ -n "$newest" ] && [ "$(printf \'%s\\n%s\\n\' "$newest" "$VERSION" | sort -V | tail -n 1)" != "$VERSION" ]; then\n'
    '            echo "::error::the newest release is $newest, and $VERSION is lower."\n'
    '            exit 1\n'
    '          fi\n'
    '\n'
    '      # Again here, with refs fetched after the approval: an earlier release that was cut while this one\n'
    '      # waited is not in main yet, and this commit does not hold it.\n'
    '      - name: Check again that every earlier release is in main and in the commit\n'
    '        env:\n'
    '          COMMIT: ${{ needs.check.outputs.commit }}\n'
    '          VERSION: ${{ needs.check.outputs.version }}\n'
    '        run: |\n'
    "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
    '          for tag in $(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p"); do\n'
    '            tagged=$(git rev-parse "refs/tags/$tag^{commit}")\n'
    '            if [ "$tag" != "$VERSION" ] && [ "$(printf \'%s\\n%s\\n\' "$tag" "$VERSION" | sort -V | head -n 1)" = "$tag" ]; then\n'
    '              if [ "$(git merge-base "$tagged" refs/remotes/origin/main)" != "$tagged" ]; then\n'
    '                echo "::error::release $tag is not in main: its release or hotfix branch has not merged back with a merge commit."\n'
    '                exit 1\n'
    '              fi\n'
    '              if [ "$(git merge-base "$tagged" "$COMMIT")" != "$tagged" ]; then\n'
    '                echo "::error::release $tag is not in $COMMIT: merge main into the branch and pass CI there before cutting $VERSION."\n'
    '                exit 1\n'
    '              fi\n'
    '            fi\n'
    '          done\n'
    '\n'
    '      # A tag already on this commit is a resumed release and is not pushed twice. One on another commit is\n'
    '      # a number already spent.\n'
    '      - name: Create the tag\n'
    '        env:\n'
    '          VERSION: ${{ needs.check.outputs.version }}\n'
    '          COMMIT: ${{ needs.check.outputs.commit }}\n'
    '          RELEASE_DEPLOY_KEY: ${{ secrets.RELEASE_DEPLOY_KEY }}\n'
    '          GH_TOKEN: ${{ github.token }}\n'
    '        run: |\n'
    '          tagged=\n'
    '          if [ -n "$(git tag --list "$VERSION")" ]; then\n'
    '            tagged=$(git rev-parse "refs/tags/$VERSION^{commit}")\n'
    '          fi\n'
    '          if [ -n "$tagged" ] && [ "$tagged" != "$COMMIT" ]; then\n'
    '            echo "::error::tag $VERSION already names $tagged, not $COMMIT. Take the next version."\n'
    '            exit 1\n'
    '          fi\n'
    '          if [ -z "$tagged" ]; then\n'
    "            # GitHub's host keys come from its API over HTTPS, so the SSH connection is verified rather\n"
    '            # than trusted on first use.\n'
    '            umask 077\n'
    '            key="$RUNNER_TEMP/release-key"\n'
    '            hosts="$RUNNER_TEMP/github-known-hosts"\n'
    '            trap \'rm -f "$key"\' EXIT\n'
    '            printf \'%s\\n\' "$RELEASE_DEPLOY_KEY" > "$key"\n'
    '            gh api meta --jq \'.ssh_keys[] | "github.com " + .\' > "$hosts"\n'
    '            git config user.name "github-actions[bot]"\n'
    '            git config user.email "github-actions[bot]@users.noreply.github.com"\n'
    '            # The SDK, the version and the run that made it. No person: the repository is public and a tag is\n'
    '            # permanent, and the run records who dispatched and who approved.\n'
    '            git tag -a "$VERSION" -m "Payabli Android SDK $VERSION" \\\n'
    '              -m "Released by $GITHUB_SERVER_URL/$GITHUB_REPOSITORY/actions/runs/$GITHUB_RUN_ID" "$COMMIT"\n'
    '            GIT_SSH_COMMAND="ssh -i $key -o IdentitiesOnly=yes -o StrictHostKeyChecking=yes -o UserKnownHostsFile=$hosts" \\\n'
    '              git push "git@github.com:$GITHUB_REPOSITORY.git" "refs/tags/$VERSION"\n'
    '          fi\n'
    '\n'
)
RELEASE_TAG_THEN_SUBJECT = (
    '      # For the uploader, and the tags and main the steps below read. Named by SHA: a branch ref makes the\n'
    '      # checkout pin origin/main back to the dispatch-time commit when main has moved since, and the checks\n'
    '      # below need main as it is now.\n'
    '      - uses: actions/checkout@PIN\n'
    '        with:\n'
    '          ref: ${{ github.sha }}\n'
    '          fetch-depth: 0\n'
    '          persist-credentials: false\n'
    '\n'
    '      # Again here, where the tag is created: a release cut while this one waited for approval may have\n'
    '      # tagged a newer version since the check ran.\n'
    '      - name: Check the version is not below the newest release\n'
    '        env:\n'
    '          VERSION: ${{ needs.check.outputs.version }}\n'
    '        run: |\n'
    "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
    '          newest=$(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p" | sort -V | tail -n 1)\n'
    '          if [ -n "$newest" ] && [ "$(printf \'%s\\n%s\\n\' "$newest" "$VERSION" | sort -V | tail -n 1)" != "$VERSION" ]; then\n'
    '            echo "::error::the newest release is $newest, and $VERSION is lower."\n'
    '            exit 1\n'
    '          fi\n'
    '\n'
    '      # Again here, with refs fetched after the approval: an earlier release that was cut while this one\n'
    '      # waited is not in main yet, and this commit does not hold it.\n'
    '      - name: Check again that every earlier release is in main and in the commit\n'
    '        env:\n'
    '          COMMIT: ${{ needs.check.outputs.commit }}\n'
    '          VERSION: ${{ needs.check.outputs.version }}\n'
    '        run: |\n'
    "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
    '          for tag in $(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p"); do\n'
    '            tagged=$(git rev-parse "refs/tags/$tag^{commit}")\n'
    '            if [ "$tag" != "$VERSION" ] && [ "$(printf \'%s\\n%s\\n\' "$tag" "$VERSION" | sort -V | head -n 1)" = "$tag" ]; then\n'
    '              if [ "$(git merge-base "$tagged" refs/remotes/origin/main)" != "$tagged" ]; then\n'
    '                echo "::error::release $tag is not in main: its release or hotfix branch has not merged back with a merge commit."\n'
    '                exit 1\n'
    '              fi\n'
    '              if [ "$(git merge-base "$tagged" "$COMMIT")" != "$tagged" ]; then\n'
    '                echo "::error::release $tag is not in $COMMIT: merge main into the branch and pass CI there before cutting $VERSION."\n'
    '                exit 1\n'
    '              fi\n'
    '            fi\n'
    '          done\n'
    '\n'
    '      # A tag already on this commit is a resumed release and is not pushed twice. One on another commit is\n'
    '      # a number already spent.\n'
    '      - name: Create the tag\n'
    '        env:\n'
    '          VERSION: ${{ needs.check.outputs.version }}\n'
    '          COMMIT: ${{ needs.check.outputs.commit }}\n'
    '          RELEASE_DEPLOY_KEY: ${{ secrets.RELEASE_DEPLOY_KEY }}\n'
    '          GH_TOKEN: ${{ github.token }}\n'
    '        run: |\n'
    '          tagged=\n'
    '          if [ -n "$(git tag --list "$VERSION")" ]; then\n'
    '            tagged=$(git rev-parse "refs/tags/$VERSION^{commit}")\n'
    '          fi\n'
    '          if [ -n "$tagged" ] && [ "$tagged" != "$COMMIT" ]; then\n'
    '            echo "::error::tag $VERSION already names $tagged, not $COMMIT. Take the next version."\n'
    '            exit 1\n'
    '          fi\n'
    '          if [ -z "$tagged" ]; then\n'
    "            # GitHub's host keys come from its API over HTTPS, so the SSH connection is verified rather\n"
    '            # than trusted on first use.\n'
    '            umask 077\n'
    '            key="$RUNNER_TEMP/release-key"\n'
    '            hosts="$RUNNER_TEMP/github-known-hosts"\n'
    '            trap \'rm -f "$key"\' EXIT\n'
    '            printf \'%s\\n\' "$RELEASE_DEPLOY_KEY" > "$key"\n'
    '            gh api meta --jq \'.ssh_keys[] | "github.com " + .\' > "$hosts"\n'
    '            git config user.name "github-actions[bot]"\n'
    '            git config user.email "github-actions[bot]@users.noreply.github.com"\n'
    '            # The SDK, the version and the run that made it. No person: the repository is public and a tag is\n'
    '            # permanent, and the run records who dispatched and who approved.\n'
    '            git tag -a "$VERSION" -m "Payabli Android SDK $VERSION" \\\n'
    '              -m "Released by $GITHUB_SERVER_URL/$GITHUB_REPOSITORY/actions/runs/$GITHUB_RUN_ID" "$COMMIT"\n'
    '            GIT_SSH_COMMAND="ssh -i $key -o IdentitiesOnly=yes -o StrictHostKeyChecking=yes -o UserKnownHostsFile=$hosts" \\\n'
    '              git push "git@github.com:$GITHUB_REPOSITORY.git" "refs/tags/$VERSION"\n'
    '          fi\n'
    '\n'
    "      # The same check as qa-snapshot.yml, in the release environment's form.\n"
    '      - name: Check the OIDC subject the trust policies expect\n'
    '        env:\n'
    '          EXPECTED: repo:payabli@139794672/sdk-android@1311286517:environment:release\n'
    '        run: |\n'
    '          claims=$(curl -sSf -H "Authorization: bearer $ACTIONS_ID_TOKEN_REQUEST_TOKEN" \\\n'
    '            "$ACTIONS_ID_TOKEN_REQUEST_URL&audience=sts.amazonaws.com" |\n'
    '            python3 -c \'import base64,json,sys; t=json.load(sys.stdin)["value"].split(".")[1]; print(base64.urlsafe_b64decode(t + "=" * (-len(t) % 4)).decode())\')\n'
    '          sub=$(printf \'%s\' "$claims" | python3 -c \'import json,sys; print(json.load(sys.stdin)["sub"])\')\n'
    '          echo "subject presented: $sub"\n'
    '          if [ "$sub" != "$EXPECTED" ]; then\n'
    '            echo "::error::this run presents \'$sub\', and the release role grants \'$EXPECTED\'."\n'
    '            echo "::error::GitHub\'s immutable subject claim setting for this repository may have moved."\n'
    '            echo "::error::The trust policies are Terraform in payabli/infrastructure, frontend/cdn/oidc.tf."\n'
    '            exit 1\n'
    '          fi\n'
    '\n'
)
RELEASE_TAG_THEN_UPLOAD = (
    '      # A tag already on this commit is a resumed release and is not pushed twice. One on another commit is\n'
    '      # a number already spent.\n'
    '      - name: Create the tag\n'
    '        env:\n'
    '          VERSION: ${{ needs.check.outputs.version }}\n'
    '          COMMIT: ${{ needs.check.outputs.commit }}\n'
    '          RELEASE_DEPLOY_KEY: ${{ secrets.RELEASE_DEPLOY_KEY }}\n'
    '          GH_TOKEN: ${{ github.token }}\n'
    '        run: |\n'
    '          tagged=\n'
    '          if [ -n "$(git tag --list "$VERSION")" ]; then\n'
    '            tagged=$(git rev-parse "refs/tags/$VERSION^{commit}")\n'
    '          fi\n'
    '          if [ -n "$tagged" ] && [ "$tagged" != "$COMMIT" ]; then\n'
    '            echo "::error::tag $VERSION already names $tagged, not $COMMIT. Take the next version."\n'
    '            exit 1\n'
    '          fi\n'
    '          if [ -z "$tagged" ]; then\n'
    "            # GitHub's host keys come from its API over HTTPS, so the SSH connection is verified rather\n"
    '            # than trusted on first use.\n'
    '            umask 077\n'
    '            key="$RUNNER_TEMP/release-key"\n'
    '            hosts="$RUNNER_TEMP/github-known-hosts"\n'
    '            trap \'rm -f "$key"\' EXIT\n'
    '            printf \'%s\\n\' "$RELEASE_DEPLOY_KEY" > "$key"\n'
    '            gh api meta --jq \'.ssh_keys[] | "github.com " + .\' > "$hosts"\n'
    '            git config user.name "github-actions[bot]"\n'
    '            git config user.email "github-actions[bot]@users.noreply.github.com"\n'
    '            # The SDK, the version and the run that made it. No person: the repository is public and a tag is\n'
    '            # permanent, and the run records who dispatched and who approved.\n'
    '            git tag -a "$VERSION" -m "Payabli Android SDK $VERSION" \\\n'
    '              -m "Released by $GITHUB_SERVER_URL/$GITHUB_REPOSITORY/actions/runs/$GITHUB_RUN_ID" "$COMMIT"\n'
    '            GIT_SSH_COMMAND="ssh -i $key -o IdentitiesOnly=yes -o StrictHostKeyChecking=yes -o UserKnownHostsFile=$hosts" \\\n'
    '              git push "git@github.com:$GITHUB_REPOSITORY.git" "refs/tags/$VERSION"\n'
    '          fi\n'
    '\n'
    '      - uses: actions/download-artifact@PIN\n'
    '        with:\n'
    '          name: staging-repo\n'
    '          path: build/staging-repo\n'
    '\n'
    '      - name: Authenticate to AWS\n'
    '        uses: aws-actions/configure-aws-credentials@PIN\n'
    '        with:\n'
    '          role-to-assume: ${{ vars.AWS_RELEASE_PUBLISH_ROLE_ARN }}\n'
    '          aws-region: ${{ vars.AWS_SDK_CDN_REGION }}\n'
    '\n'
    '      # The account comes off the role ARN, so there is one copy of it. Re-running this job against the\n'
    '      # same build reports every key already written as present. A rebuild does not: its bytes differ,\n'
    '      # and the uploader refuses a key that holds different ones. Unbuffered, so a cancelled upload still\n'
    '      # logs the keys it wrote.\n'
    '      - name: Upload the staging tree\n'
    '        env:\n'
    '          VERSION: ${{ needs.check.outputs.version }}\n'
    '          ROLE_ARN: ${{ vars.AWS_RELEASE_PUBLISH_ROLE_ARN }}\n'
    '          AWS_SDK_CDN_BUCKET: ${{ vars.AWS_SDK_CDN_BUCKET }}\n'
    '          PYTHONUNBUFFERED: "1"\n'
    '        run: |\n'
    '          AWS_SDK_CDN_ACCOUNT=$(echo "$ROLE_ARN" | cut -d: -f5)\n'
    '          export AWS_SDK_CDN_ACCOUNT\n'
    '          python3 .github/scripts/publish_staging.py --prefix maven --version "$VERSION"\n'
    '\n'
)
RELEASE_UPLOAD_THEN_TAG = (
    '      - uses: actions/download-artifact@PIN\n'
    '        with:\n'
    '          name: staging-repo\n'
    '          path: build/staging-repo\n'
    '\n'
    '      - name: Authenticate to AWS\n'
    '        uses: aws-actions/configure-aws-credentials@PIN\n'
    '        with:\n'
    '          role-to-assume: ${{ vars.AWS_RELEASE_PUBLISH_ROLE_ARN }}\n'
    '          aws-region: ${{ vars.AWS_SDK_CDN_REGION }}\n'
    '\n'
    '      # The account comes off the role ARN, so there is one copy of it. Re-running this job against the\n'
    '      # same build reports every key already written as present. A rebuild does not: its bytes differ,\n'
    '      # and the uploader refuses a key that holds different ones. Unbuffered, so a cancelled upload still\n'
    '      # logs the keys it wrote.\n'
    '      - name: Upload the staging tree\n'
    '        env:\n'
    '          VERSION: ${{ needs.check.outputs.version }}\n'
    '          ROLE_ARN: ${{ vars.AWS_RELEASE_PUBLISH_ROLE_ARN }}\n'
    '          AWS_SDK_CDN_BUCKET: ${{ vars.AWS_SDK_CDN_BUCKET }}\n'
    '          PYTHONUNBUFFERED: "1"\n'
    '        run: |\n'
    '          AWS_SDK_CDN_ACCOUNT=$(echo "$ROLE_ARN" | cut -d: -f5)\n'
    '          export AWS_SDK_CDN_ACCOUNT\n'
    '          python3 .github/scripts/publish_staging.py --prefix maven --version "$VERSION"\n'
    '\n'
    '      # A tag already on this commit is a resumed release and is not pushed twice. One on another commit is\n'
    '      # a number already spent.\n'
    '      - name: Create the tag\n'
    '        env:\n'
    '          VERSION: ${{ needs.check.outputs.version }}\n'
    '          COMMIT: ${{ needs.check.outputs.commit }}\n'
    '          RELEASE_DEPLOY_KEY: ${{ secrets.RELEASE_DEPLOY_KEY }}\n'
    '          GH_TOKEN: ${{ github.token }}\n'
    '        run: |\n'
    '          tagged=\n'
    '          if [ -n "$(git tag --list "$VERSION")" ]; then\n'
    '            tagged=$(git rev-parse "refs/tags/$VERSION^{commit}")\n'
    '          fi\n'
    '          if [ -n "$tagged" ] && [ "$tagged" != "$COMMIT" ]; then\n'
    '            echo "::error::tag $VERSION already names $tagged, not $COMMIT. Take the next version."\n'
    '            exit 1\n'
    '          fi\n'
    '          if [ -z "$tagged" ]; then\n'
    "            # GitHub's host keys come from its API over HTTPS, so the SSH connection is verified rather\n"
    '            # than trusted on first use.\n'
    '            umask 077\n'
    '            key="$RUNNER_TEMP/release-key"\n'
    '            hosts="$RUNNER_TEMP/github-known-hosts"\n'
    '            trap \'rm -f "$key"\' EXIT\n'
    '            printf \'%s\\n\' "$RELEASE_DEPLOY_KEY" > "$key"\n'
    '            gh api meta --jq \'.ssh_keys[] | "github.com " + .\' > "$hosts"\n'
    '            git config user.name "github-actions[bot]"\n'
    '            git config user.email "github-actions[bot]@users.noreply.github.com"\n'
    '            # The SDK, the version and the run that made it. No person: the repository is public and a tag is\n'
    '            # permanent, and the run records who dispatched and who approved.\n'
    '            git tag -a "$VERSION" -m "Payabli Android SDK $VERSION" \\\n'
    '              -m "Released by $GITHUB_SERVER_URL/$GITHUB_REPOSITORY/actions/runs/$GITHUB_RUN_ID" "$COMMIT"\n'
    '            GIT_SSH_COMMAND="ssh -i $key -o IdentitiesOnly=yes -o StrictHostKeyChecking=yes -o UserKnownHostsFile=$hosts" \\\n'
    '              git push "git@github.com:$GITHUB_REPOSITORY.git" "refs/tags/$VERSION"\n'
    '          fi\n'
    '\n'
)
RELEASE_UPLOAD_THEN_NOTES = (
    '      # The account comes off the role ARN, so there is one copy of it. Re-running this job against the\n'
    '      # same build reports every key already written as present. A rebuild does not: its bytes differ,\n'
    '      # and the uploader refuses a key that holds different ones. Unbuffered, so a cancelled upload still\n'
    '      # logs the keys it wrote.\n'
    '      - name: Upload the staging tree\n'
    '        env:\n'
    '          VERSION: ${{ needs.check.outputs.version }}\n'
    '          ROLE_ARN: ${{ vars.AWS_RELEASE_PUBLISH_ROLE_ARN }}\n'
    '          AWS_SDK_CDN_BUCKET: ${{ vars.AWS_SDK_CDN_BUCKET }}\n'
    '          PYTHONUNBUFFERED: "1"\n'
    '        run: |\n'
    '          AWS_SDK_CDN_ACCOUNT=$(echo "$ROLE_ARN" | cut -d: -f5)\n'
    '          export AWS_SDK_CDN_ACCOUNT\n'
    '          python3 .github/scripts/publish_staging.py --prefix maven --version "$VERSION"\n'
    '\n'
    '      # Notes only. The binary is at the Maven origin, and a release asset cannot front a Maven layout. A\n'
    '      # re-run whose release already exists leaves it as it is.\n'
    '      - name: Create the GitHub Release\n'
    '        env:\n'
    '          GH_TOKEN: ${{ github.token }}\n'
    '          TAG: ${{ needs.check.outputs.version }}\n'
    '          # Through the environment, so the text is never parsed as shell.\n'
    '          RELEASE_NOTES: ${{ inputs.release_notes }}\n'
    '        run: |\n'
    '          existing=$(gh release list --repo "$GITHUB_REPOSITORY" --limit 1000 --json tagName \\\n'
    '            --jq ".[] | select(.tagName == \\"$TAG\\") | .tagName")\n'
    '          if [ -n "$existing" ]; then\n'
    '            echo "release $TAG already exists"\n'
    '          else\n'
    '            printf \'%s\\n\' "$RELEASE_NOTES" > "$RUNNER_TEMP/release-notes.md"\n'
    '            gh release create "$TAG" --repo "$GITHUB_REPOSITORY" --verify-tag --title "Payabli Android SDK $TAG" \\\n'
    '              --notes-file "$RUNNER_TEMP/release-notes.md"\n'
    '          fi\n'
)
RELEASE_NOTES_THEN_UPLOAD = (
    '      # Notes only. The binary is at the Maven origin, and a release asset cannot front a Maven layout. A\n'
    '      # re-run whose release already exists leaves it as it is.\n'
    '      - name: Create the GitHub Release\n'
    '        env:\n'
    '          GH_TOKEN: ${{ github.token }}\n'
    '          TAG: ${{ needs.check.outputs.version }}\n'
    '          # Through the environment, so the text is never parsed as shell.\n'
    '          RELEASE_NOTES: ${{ inputs.release_notes }}\n'
    '        run: |\n'
    '          existing=$(gh release list --repo "$GITHUB_REPOSITORY" --limit 1000 --json tagName \\\n'
    '            --jq ".[] | select(.tagName == \\"$TAG\\") | .tagName")\n'
    '          if [ -n "$existing" ]; then\n'
    '            echo "release $TAG already exists"\n'
    '          else\n'
    '            printf \'%s\\n\' "$RELEASE_NOTES" > "$RUNNER_TEMP/release-notes.md"\n'
    '            gh release create "$TAG" --repo "$GITHUB_REPOSITORY" --verify-tag --title "Payabli Android SDK $TAG" \\\n'
    '              --notes-file "$RUNNER_TEMP/release-notes.md"\n'
    '          fi\n'
    '      # The account comes off the role ARN, so there is one copy of it. Re-running this job against the\n'
    '      # same build reports every key already written as present. A rebuild does not: its bytes differ,\n'
    '      # and the uploader refuses a key that holds different ones. Unbuffered, so a cancelled upload still\n'
    '      # logs the keys it wrote.\n'
    '      - name: Upload the staging tree\n'
    '        env:\n'
    '          VERSION: ${{ needs.check.outputs.version }}\n'
    '          ROLE_ARN: ${{ vars.AWS_RELEASE_PUBLISH_ROLE_ARN }}\n'
    '          AWS_SDK_CDN_BUCKET: ${{ vars.AWS_SDK_CDN_BUCKET }}\n'
    '          PYTHONUNBUFFERED: "1"\n'
    '        run: |\n'
    '          AWS_SDK_CDN_ACCOUNT=$(echo "$ROLE_ARN" | cut -d: -f5)\n'
    '          export AWS_SDK_CDN_ACCOUNT\n'
    '          python3 .github/scripts/publish_staging.py --prefix maven --version "$VERSION"\n'
    '\n'
)

# The live reporter, whose allowlist is what keeps a submitted value out of the channel.
LIVE_POSTER = WORK / "live_slack.py"
SOURCE = {
    COLLECTOR: SDK / ".github/scripts/nightly_report.py",
    POSTER: SDK / ".github/scripts/nightly_slack.py",
    PACK: SDK / ".github/scripts/pack_results.sh",
    LIVE_POSTER: SDK / ".github/scripts/live_slack.py",
    LIVE_FLOWS: SDK / ".github/workflows/live-flows.yml",
    LIVE_QA: SDK / ".github/workflows/live-qa.yml",
    LIVE_SANDBOX: SDK / ".github/workflows/live-sandbox.yml",
    NIGHTLY: SDK / ".github/workflows/nightly.yml",
    SCRIPTS: SDK / ".github/workflows/scripts.yml",
    MIRROR: SDK / ".github/workflows/card-reader-mirror.yml",
    PROPOSE: SDK / ".github/workflows/card-reader-propose.yml",
    MIRROR_SCRIPT: SDK / ".github/scripts/mirror_card_reader.py",
    QA: SDK / ".github/workflows/qa-snapshot.yml",
    RELEASE: SDK / ".github/workflows/release.yml",
    PUBLISHER: SDK / ".github/scripts/publish_staging.py",
    CI: SDK / ".github/workflows/ci.yml",
    PUBLIC_SURFACE: SDK / ".github/workflows/public-surface.yml",
    SOURCE_BRANCH: SDK / ".github/workflows/source-branch.yml",
    NIGHTLY_REPORT: SDK / ".github/workflows/nightly-report.yml",
    SONAR: SDK / ".github/workflows/sonar.yml",
}

# (description, target file, half to run, anchor, replacement)
MUTATIONS = [
    ("QA snapshot publishes on every merge to main again", QA, "workflows",
     "on:\n  workflow_dispatch:\n", "on:\n  push:\n    branches: [main]\n  workflow_dispatch:\n"),

    ("QA snapshot triggers on a tag, which the snapshot role cannot assume", QA, "workflows",
     "on:\n  workflow_dispatch:\n", "on:\n  workflow_dispatch:\n  push:\n    tags: ['*']\n"),

    ("QA snapshot builds a ref other than the commit the check passed", QA, "workflows",
     "    name: Build the snapshot\n    needs: [check]\n    runs-on: ubuntu-latest\n    # The Maven credential is an environment secret, released only to a run on main, release/* or hotfix/*. A\n    # dispatch from any other branch is refused at the environment.\n    environment: ci-protected\n    permissions:\n      contents: read\n    steps:\n      - uses: actions/checkout@PIN\n"
     "        with:\n          ref: ${{ needs.check.outputs.commit }}\n",
     "    name: Build the snapshot\n    needs: [check]\n    runs-on: ubuntu-latest\n    # The Maven credential is an environment secret, released only to a run on main, release/* or hotfix/*. A\n    # dispatch from any other branch is refused at the environment.\n    environment: ci-protected\n    permissions:\n      contents: read\n    steps:\n      - uses: actions/checkout@PIN\n"
     "        with:\n          ref: main\n"),

    ("QA snapshot tests the branch's head rather than the commit the check passed", QA, "workflows",
     "    name: Test the snapshot\n    needs: [check]\n    runs-on: ubuntu-latest\n    # The Maven credential is an environment secret, released only to a run on main, release/* or hotfix/*. A\n    # dispatch from any other branch is refused at the environment.\n    environment: ci-protected\n    permissions:\n      contents: read\n    steps:\n      - uses: actions/checkout@PIN\n"
     "        with:\n          ref: ${{ needs.check.outputs.commit }}\n",
     "    name: Test the snapshot\n    needs: [check]\n    runs-on: ubuntu-latest\n    # The Maven credential is an environment secret, released only to a run on main, release/* or hotfix/*. A\n    # dispatch from any other branch is refused at the environment.\n    environment: ci-protected\n    permissions:\n      contents: read\n    steps:\n      - uses: actions/checkout@PIN\n"),

    ("CI calls the publisher again, so a merge to main publishes", CI, "workflows",
     "  card-present:\n    name: Build & Test (card-present)\n",
     "  qa-snapshot:\n    uses: ./.github/workflows/qa-snapshot.yml\n\n  card-present:\n    name: Build & Test (card-present)\n"),

    ("CI grants the publishing token at the workflow level, so every job inherits it", CI, "workflows",
     "permissions:\n  contents: read\n", "permissions:\n  contents: read\n  id-token: write\n"),

    ("QA snapshot declares the card reader credential for the whole workflow", QA, "workflows",
     "permissions:\n  contents: read\n", "env:\n  PAYABLI_MAVEN_USER: x\npermissions:\n  contents: read\n"),

    ("A job CI waits for is allowed to fail without failing the run", CI, "workflows",
     "  instrumented:\n", "  instrumented:\n    continue-on-error: true\n"),

    ("A step of a job CI waits for is allowed to fail, leaving the job green", CI, "workflows",
     "      - name: Unit tests\n        run: ./gradlew :core:test",
     "      - name: Unit tests\n        continue-on-error: true\n        run: ./gradlew :core:test"),

    ("A dispatched QA snapshot masks a failed suite with || true", QA, "workflows",
     ":taptopay:test :example:test", ":taptopay:test :example:test || true"),

    # Three trailing backslashes are a literal backslash and an escaped newline, so the shell joins the
    # lines and reads one masked command. A test for one backslash that refuses two does not.
    ("CI masks a failed unit suite across an odd run of backslashes", CI, "workflows",
     "        run: ./gradlew :core:test :payin:test :telemetry:test :testutils:test\n",
     "        run: |\n          ./gradlew :core:test :payin:test :telemetry:test :testutils:test \\\\\\\n"
     "          || true\n"),

    # Nothing waits for the suite, so its status is never read at all: the step reports that the job
    # started and the runner tears the process down at the end of the step.
    ("CI backgrounds the unit suites, so nothing reads their status", CI, "workflows",
     "        run: ./gradlew :core:test :payin:test :telemetry:test :testutils:test\n",
     "        run: |\n          ./gradlew :core:test :payin:test :telemetry:test :testutils:test &\n"
     "          echo started\n"),

    # The condition is YAML rather than shell, so no command is masked and nothing is written into the
    # script at all. The step is skipped, every task name stays where a reader sees them, and the job
    # succeeds having run no unit suite.
    ("CI skips the unit suites with a step condition", CI, "workflows",
     "      - name: Unit tests\n        run: ./gradlew :core:test",
     "      - name: Unit tests\n        if: false\n        run: ./gradlew :core:test"),

    # The condition is false, so the suites never run. Every task name is still where a reader looking
    # for them sees them, and the step exits 0 having tested nothing.
    ("CI wraps the unit suites in a condition that is never true", CI, "workflows",
     "        run: ./gradlew :core:test :payin:test :telemetry:test :testutils:test\n",
     "        run: |\n          if [ -n \"\" ]; then\n"
     "            ./gradlew :core:test :payin:test :telemetry:test :testutils:test\n          fi\n"),

    # The instrumented suite is not in a `run:` at all: the emulator action takes it as an input, so a
    # reader that knows only about `run:` finds nothing to object to, and the run a release reads is green
    # behind a red device suite.
    ("CI masks the instrumented suite inside the emulator action's script", CI, "workflows",
     "            -Pandroid.testInstrumentationRunnerArguments.notAnnotation="
     "com.payabli.sdk.core.ManualDeviceTest,com.payabli.sdk.payin.ManualDeviceTest\n",
     "            -Pandroid.testInstrumentationRunnerArguments.notAnnotation="
     "com.payabli.sdk.core.ManualDeviceTest,com.payabli.sdk.payin.ManualDeviceTest || true\n"),

    # `-e` does not apply to a command in an AND list other than the last, so the suite's failure is read
    # as an answer and the step carries on to the line after it. Nothing is declared and no idiom from any
    # denylist appears.
    ("CI masks a failed unit suite on the left of an AND list", CI, "workflows",
     "        run: ./gradlew :core:test :payin:test :telemetry:test :testutils:test\n",
     "        run: |\n          ./gradlew :core:test :payin:test :telemetry:test :testutils:test"
     " && echo passed\n          echo finished\n"),

    # Split across a continuation, so neither physical line is a finding on its own: the first is an
    # unterminated escape that tokenises to nothing, and the second is an operator with no command in
    # front of it. The shell runs one masked command.
    ("CI masks a failed unit suite across a line continuation", CI, "workflows",
     "        run: ./gradlew :core:test :payin:test :telemetry:test :testutils:test\n",
     "        run: |\n          ./gradlew :core:test :payin:test :telemetry:test :testutils:test \\\n"
     "          || true\n"),

    # Nothing follows the command at all: the shell inverts its status, so the red suite reports success
    # and errexit does not apply to a command it negates. Every suite name is still there.
    #
    # Quoted, because unquoted it would not be this at all: a leading `!` in a plain scalar is YAML's tag
    # indicator and the loader strips it, so the shell receives the command it always ran and the
    # mutation would pass for a reason that has nothing to do with the check.
    ("CI negates a unit suite, so a red one reports success", CI, "workflows",
     "        run: ./gradlew :core:test :payin:test :telemetry:test :testutils:test\n"
     "          :example:testCardNotPresentDebugUnitTest\n",
     '        run: "! ./gradlew :core:test :payin:test :telemetry:test :testutils:test'
     ' :example:testCardNotPresentDebugUnitTest"\n'),

    # Nothing is declared: no continue-on-error, no shell override, and the command still exits 0 after
    # a red suite. The run is green, and a release can name its commit.
    ("CI masks a failed unit suite with a command the publish never reads", CI, "workflows",
     "        run: ./gradlew :core:test :payin:test :telemetry:test :testutils:test\n",
     "        run: ./gradlew :core:test :payin:test :telemetry:test :testutils:test || echo ignored\n"),

    # The signature gate's four lines, each removed on its own: the step itself, the delete that
    # makes a skipped generation fail, the tracked-path guard, and the diff. Deleting the step
    # removes the guarantee while every suite stays green; removing any one command leaves the step
    # named and the rest of its lines where a reader sees them.
    ("The pull-request gate drops its step, so the committed signature goes unchecked",
     PUBLIC_SURFACE, "workflows",
     "      - name: Public surface\n        run: |\n          rm core/api/release.txt payin/api/release.txt telemetry/api/release.txt\n"
     "          ./gradlew :core:metalavaGenerateSignatureRelease :payin:metalavaGenerateSignatureRelease :telemetry:metalavaGenerateSignatureRelease\n"
     "          git ls-files --error-unmatch core/api/release.txt payin/api/release.txt telemetry/api/release.txt\n"
     "          git diff --exit-code -- core/api/release.txt payin/api/release.txt telemetry/api/release.txt\n",
     ""),

    ("The pull-request gate regenerates the signature without deleting it, so a skipped generation"
     " passes", PUBLIC_SURFACE, "workflows", "          rm core/api/release.txt payin/api/release.txt telemetry/api/release.txt\n", ""),

    ("The pull-request gate drops the tracked-path guard, so a signature nothing commits reads as"
     " clean", PUBLIC_SURFACE, "workflows",
     "          git ls-files --error-unmatch core/api/release.txt payin/api/release.txt telemetry/api/release.txt\n", ""),

    ("The pull-request gate drops the diff, so the regenerated signature is never compared",
     PUBLIC_SURFACE, "workflows", "          git diff --exit-code -- core/api/release.txt payin/api/release.txt telemetry/api/release.txt\n", ""),

    # Every command word survives in an echo, so a flattened read of the step passes while the shell
    # runs no command of the gate at all.
    ("The pull-request gate echoes its commands, so every word is present and nothing runs",
     PUBLIC_SURFACE, "workflows",
     "          rm core/api/release.txt payin/api/release.txt telemetry/api/release.txt\n          ./gradlew :core:metalavaGenerateSignatureRelease :payin:metalavaGenerateSignatureRelease :telemetry:metalavaGenerateSignatureRelease\n"
     "          git ls-files --error-unmatch core/api/release.txt payin/api/release.txt telemetry/api/release.txt\n"
     "          git diff --exit-code -- core/api/release.txt payin/api/release.txt telemetry/api/release.txt\n",
     "          echo rm core/api/release.txt payin/api/release.txt telemetry/api/release.txt\n"
     "          echo ./gradlew :core:metalavaGenerateSignatureRelease :payin:metalavaGenerateSignatureRelease :telemetry:metalavaGenerateSignatureRelease\n"
     "          echo git ls-files --error-unmatch core/api/release.txt payin/api/release.txt telemetry/api/release.txt\n"
     "          echo git diff --exit-code -- core/api/release.txt payin/api/release.txt telemetry/api/release.txt\n"),

    # Every command runs, each intact, but the diff is first: it compares the checkout's committed
    # record against itself, and the regeneration's drift lands after nothing compares it again.
    ("The pull-request gate diffs the record before regenerating it, so the comparison reads the"
     " checkout", PUBLIC_SURFACE, "workflows",
     "          rm core/api/release.txt payin/api/release.txt telemetry/api/release.txt\n          ./gradlew :core:metalavaGenerateSignatureRelease :payin:metalavaGenerateSignatureRelease :telemetry:metalavaGenerateSignatureRelease\n"
     "          git ls-files --error-unmatch core/api/release.txt payin/api/release.txt telemetry/api/release.txt\n"
     "          git diff --exit-code -- core/api/release.txt payin/api/release.txt telemetry/api/release.txt\n",
     "          git diff --exit-code -- core/api/release.txt payin/api/release.txt telemetry/api/release.txt\n"
     "          rm core/api/release.txt payin/api/release.txt telemetry/api/release.txt\n"
     "          ./gradlew :core:metalavaGenerateSignatureRelease :payin:metalavaGenerateSignatureRelease :telemetry:metalavaGenerateSignatureRelease\n"
     "          git ls-files --error-unmatch core/api/release.txt payin/api/release.txt telemetry/api/release.txt\n"),

    # A release names a commit that passed CI on its release branch, so a gate inside CI is one a release depends
    # on through CI: this puts it back, rebuilding the coupling the separate workflow removed.
    ("CI carries the gate again, so a release depends on it through CI", CI, "workflows",
     "      # The public-surface gate runs in its own workflow, on the pull request: a release names a\n"
     "      # commit that passed this workflow on its release branch, so a gate inside it is one a release\n"
     "      # depends on through CI.\n\n"
     "      - name: Unit tests\n",
     "      # The public-surface gate runs in its own workflow, on the pull request: a release names a\n"
     "      # commit that passed this workflow on its release branch, so a gate inside it is one a release\n"
     "      # depends on through CI.\n\n"
     "      - name: Public surface\n"
     "        run: |\n"
     "          rm core/api/release.txt\n"
     "          ./gradlew :core:metalavaGenerateSignatureRelease\n"
     "          git ls-files --error-unmatch core/api/release.txt\n"
     "          git diff --exit-code -- core/api/release.txt\n\n"
     "      - name: Unit tests\n"),

    # A mismatch past the publish step publishes anyway: the upload job needs the build job, and a
    # green build is all it sees.
    ("The release drops its gate, so a corrupted record publishes", RELEASE, "workflows",
     "      - name: Public surface\n"
     "        env:\n"
     "          PAYABLI_MAVEN_USER: ${{ secrets.PAYABLI_MAVEN_US_PROD }}\n"
     "          PAYABLI_MAVEN_PASSWORD: ${{ secrets.PAYABLI_MAVEN_PW_PROD }}\n"
     "        run: |\n"
     "          rm core/api/release.txt payin/api/release.txt taptopay/api/release.txt telemetry/api/release.txt\n"
     "          ./gradlew :core:metalavaGenerateSignatureRelease :payin:metalavaGenerateSignatureRelease :taptopay:metalavaGenerateSignatureRelease :telemetry:metalavaGenerateSignatureRelease\n"
     "          git ls-files --error-unmatch core/api/release.txt payin/api/release.txt taptopay/api/release.txt telemetry/api/release.txt\n"
     "          git diff --exit-code -- core/api/release.txt payin/api/release.txt taptopay/api/release.txt telemetry/api/release.txt\n\n"
     "      - name: Publish to the staging directory\n",
     "      - name: Publish to the staging directory\n"),

    # The gate runs, each command intact, but the publish has already spent the version's staging
    # tree: a red gate cancels the upload of a tree the run already built.
    ("The release checks the record after publishing it", RELEASE, "workflows",
     "      - name: Public surface\n"
     "        env:\n"
     "          PAYABLI_MAVEN_USER: ${{ secrets.PAYABLI_MAVEN_US_PROD }}\n"
     "          PAYABLI_MAVEN_PASSWORD: ${{ secrets.PAYABLI_MAVEN_PW_PROD }}\n"
     "        run: |\n"
     "          rm core/api/release.txt payin/api/release.txt taptopay/api/release.txt telemetry/api/release.txt\n"
     "          ./gradlew :core:metalavaGenerateSignatureRelease :payin:metalavaGenerateSignatureRelease :taptopay:metalavaGenerateSignatureRelease :telemetry:metalavaGenerateSignatureRelease\n"
     "          git ls-files --error-unmatch core/api/release.txt payin/api/release.txt taptopay/api/release.txt telemetry/api/release.txt\n"
     "          git diff --exit-code -- core/api/release.txt payin/api/release.txt taptopay/api/release.txt telemetry/api/release.txt\n\n"
     "      - name: Publish to the staging directory\n"
     "        env:\n"
     "          PAYABLI_MAVEN_USER: ${{ secrets.PAYABLI_MAVEN_US_PROD }}\n"
     "          PAYABLI_MAVEN_PASSWORD: ${{ secrets.PAYABLI_MAVEN_PW_PROD }}\n"
     "        run: ./gradlew publish\n",
     "      - name: Publish to the staging directory\n"
     "        env:\n"
     "          PAYABLI_MAVEN_USER: ${{ secrets.PAYABLI_MAVEN_US_PROD }}\n"
     "          PAYABLI_MAVEN_PASSWORD: ${{ secrets.PAYABLI_MAVEN_PW_PROD }}\n"
     "        run: ./gradlew publish\n\n"
     "      - name: Public surface\n"
     "        env:\n"
     "          PAYABLI_MAVEN_USER: ${{ secrets.PAYABLI_MAVEN_US_PROD }}\n"
     "          PAYABLI_MAVEN_PASSWORD: ${{ secrets.PAYABLI_MAVEN_PW_PROD }}\n"
     "        run: |\n"
     "          rm core/api/release.txt payin/api/release.txt taptopay/api/release.txt telemetry/api/release.txt\n"
     "          ./gradlew :core:metalavaGenerateSignatureRelease :payin:metalavaGenerateSignatureRelease :taptopay:metalavaGenerateSignatureRelease :telemetry:metalavaGenerateSignatureRelease\n"
     "          git ls-files --error-unmatch core/api/release.txt payin/api/release.txt taptopay/api/release.txt telemetry/api/release.txt\n"
     "          git diff --exit-code -- core/api/release.txt payin/api/release.txt taptopay/api/release.txt telemetry/api/release.txt\n"),

    ("The pull-request gate leaves :payin's record out, so its public members change unchecked", PUBLIC_SURFACE, "workflows",
     "          git diff --exit-code -- core/api/release.txt payin/api/release.txt telemetry/api/release.txt\n",
     "          git diff --exit-code -- core/api/release.txt telemetry/api/release.txt\n"),

    # :taptopay resolves the card reader from a credentialed repository, so a gate step without the pair
    # fails on a clean runner and the release stops before it publishes.
    ("The release gate loses the card reader credential, so :taptopay cannot resolve", RELEASE, "workflows",
     "      - name: Public surface\n"
     "        env:\n"
     "          PAYABLI_MAVEN_USER: ${{ secrets.PAYABLI_MAVEN_US_PROD }}\n"
     "          PAYABLI_MAVEN_PASSWORD: ${{ secrets.PAYABLI_MAVEN_PW_PROD }}\n",
     "      - name: Public surface\n"),

    ("The release leaves :payin out of the records it checks", RELEASE, "workflows",
     "          git diff --exit-code -- core/api/release.txt payin/api/release.txt taptopay/api/release.txt telemetry/api/release.txt\n",
     "          git diff --exit-code -- core/api/release.txt taptopay/api/release.txt telemetry/api/release.txt\n"),

    ("The pull-request gate stops checking :taptopay", PUBLIC_SURFACE, "workflows",
     "          rm taptopay/api/release.txt\n", ""),

    ("A QA snapshot runs the suites under a shell without -e", QA, "workflows",
     "      - name: Unit tests\n        env:\n", "      - name: Unit tests\n        shell: bash {0}\n        env:\n"),

    ("CI groups push runs by branch, so a waiting push run is replaced by the next", CI, "workflows",
     "  group: ci-${{ github.event_name == 'pull_request' && github.ref || github.run_id }}\n",
     "  group: ci-${{ github.ref }}\n"),

    ("CI groups push runs by commit, so one commit pushed to two branches shares a group", CI, "workflows",
     "  group: ci-${{ github.event_name == 'pull_request' && github.ref || github.run_id }}\n",
     "  group: ci-${{ github.event_name == 'pull_request' && github.ref || github.sha }}\n"),

    ("CI cancels a run on a push, the run a release names", CI, "workflows",
     "  cancel-in-progress: ${{ github.event_name == 'pull_request' }}", "  cancel-in-progress: true"),

    ("CI cancels a run on a push through an expression that is not the word true", CI, "workflows",
     "  cancel-in-progress: ${{ github.event_name == 'pull_request' }}",
     "  cancel-in-progress: ${{ github.ref == github.ref }}"),

    ("QA snapshot names the uploader in an echo, so its flags are read instead", QA, "workflows",
     "          python3 .github/scripts/publish_staging.py --prefix maven-qa --version \"$VERSION\"",
     "          echo publish_staging.py --prefix maven-qa\n"
     "          python3 .github/scripts/publish_staging.py --prefix maven --version \"$VERSION\""),

    ("QA snapshot names gradlew in an echo and publishes a fixed version", QA, "workflows",
     '        run: ./gradlew publish -Ppayabli.version="$VERSION"',
     '        run: |\n          echo gradlew -Ppayabli.version="$VERSION"\n'
     '          ./gradlew publish -Ppayabli.version=0.1.0'),

    ("QA snapshot echoes the QA prefix and hands the uploader the release one", QA, "workflows",
     "          python3 .github/scripts/publish_staging.py --prefix maven-qa --version \"$VERSION\"",
     "          echo --prefix maven-qa\n"
     "          python3 .github/scripts/publish_staging.py --version \"$VERSION\" --prefix maven"),

    ("QA snapshot publishes a version the workflow fixed rather than the stamp", QA, "workflows",
     'run: ./gradlew publish -Ppayabli.version="$VERSION"',
     'run: |\n          echo -Ppayabli.version=$VERSION\n'
     '          ./gradlew publish -Ppayabli.version=0.1.0'),

    ("QA snapshot quotes the release prefix and names the QA one in a trailing comment", QA, "workflows",
     "          python3 .github/scripts/publish_staging.py --prefix maven-qa --version \"$VERSION\"",
     "          python3 .github/scripts/publish_staging.py --prefix \"maven\" --version \"$VERSION\"  "
     "# --prefix maven-qa"),

    ("QA snapshot publishes without the credential that resolves the card reader", QA, "workflows",
     "          VERSION: ${{ needs.check.outputs.version }}\n"
     "          PAYABLI_MAVEN_USER: ${{ secrets.PAYABLI_MAVEN_US_PROD }}\n"
     "          PAYABLI_MAVEN_PASSWORD: ${{ secrets.PAYABLI_MAVEN_PW_PROD }}\n"
     "        run: ./gradlew publish",
     "          VERSION: ${{ needs.check.outputs.version }}\n        run: ./gradlew publish"),

    ("QA snapshot names the QA prefix in a comment and publishes to the release one", QA, "workflows",
     "          python3 .github/scripts/publish_staging.py --prefix maven-qa --version \"$VERSION\"",
     "          # --prefix maven-qa\n"
     "          python3 .github/scripts/publish_staging.py --prefix maven --version \"$VERSION\""),

    ("QA snapshot reads the role from a secret, with the variable still named beside it", QA, "workflows",
     "          role-to-assume: ${{ vars.AWS_MAVEN_QA_PUBLISH_ROLE_ARN }}",
     "          role-to-assume: ${{ secrets.ROLE || vars.AWS_MAVEN_QA_PUBLISH_ROLE_ARN }}"),

    ("QA snapshot gains a trigger that is neither a dispatch nor a call", QA, "workflows",
     "on:\n  workflow_dispatch:\n", "on:\n  workflow_dispatch:\n  pull_request:\n"),

    ("QA snapshot builds another repository", QA, "workflows",
     "    name: Build the snapshot\n    needs: [check]\n    runs-on: ubuntu-latest\n    # The Maven credential is an environment secret, released only to a run on main, release/* or hotfix/*. A\n    # dispatch from any other branch is refused at the environment.\n    environment: ci-protected\n    permissions:\n      contents: read\n    steps:\n      - uses: actions/checkout@PIN\n"
     "        with:\n          ref: ${{ needs.check.outputs.commit }}\n",
     "    name: Build the snapshot\n    needs: [check]\n    runs-on: ubuntu-latest\n    # The Maven credential is an environment secret, released only to a run on main, release/* or hotfix/*. A\n    # dispatch from any other branch is refused at the environment.\n    environment: ci-protected\n    permissions:\n      contents: read\n    steps:\n      - uses: actions/checkout@PIN\n"
     "        with:\n          ref: ${{ needs.check.outputs.commit }}\n          repository: other/repo\n"),

    ("QA snapshot runs an action on a moving tag", QA, "workflows",
     "actions/download-artifact@PIN", "actions/download-artifact@v8"),

    ("A ci.yml job is granted the publishing token", CI, "workflows",
     "  build:\n    name: Build & Test\n    runs-on: ubuntu-latest\n",
     "  build:\n    name: Build & Test\n    runs-on: ubuntu-latest\n    permissions:\n      id-token: write\n"),


    # With abbreviation back on, `--pref` reaches `--prefix` and the later spelling wins, so a command
    # reading `--prefix maven-qa` publishes to the release prefix.
    # Mutates the uploader and is answered by a workflow check, because what it breaks is the reading of
    # the upload command rather than anything the uploader does when it runs. The half names the checks
    # that run, not the file that is edited.
    ("The uploader accepts an abbreviated option that overrides the one being checked", PUBLISHER,
     "workflows",
     "description=__doc__.splitlines()[0], allow_abbrev=False)",
     "description=__doc__.splitlines()[0])"),

    ("An occupied key holding the same bytes fails, so a half-finished run cannot be completed",
     PUBLISHER, "publisher",
     '        elif "PreconditionFailed" in r.stderr:', "        elif False:"),

    ("The uploader accepts an occupied key holding different bytes", PUBLISHER, "publisher",
     "            elif remote != local:", "            elif False:"),

    ("The uploader treats an unreadable key as published", PUBLISHER, "publisher",
     "            if remote is None:", "            if False:"),

    ("The uploader publishes a tree left by another build", PUBLISHER, "publisher",
     "    if stray:", "    if False:"),

    ("The uploader accepts a tree holding no artifact", PUBLISHER, "publisher",
     '        sys.exit(f"{staging} is empty. Run `./gradlew publish` first.")',
     "        return []"),

    ("The uploader accepts a staging tree that was never written", PUBLISHER, "publisher",
     "    if not staging.is_dir():", "    if False:"),

    ("The uploader exits 0 with failures", PUBLISHER, "publisher",
     "    return 1 if failed else 0", "    return 0"),

    ("A concurrent write is not retried, so a retryable conflict fails the publish", PUBLISHER,
     "publisher",
     '        if r.returncode != 0 and "ConditionalRequestConflict" in r.stderr:',
     "        if False:"),

    # The QA snapshot. Each of these publishes something: a tree at the wrong prefix, a coordinate every
    # build shares, or a stamp that stops sorting. All three succeed, and the run is green.
    ("QA snapshot uploads to the release prefix", QA, "workflows",
     "--prefix maven-qa", "--prefix maven"),

    # Every argument the checks read is still correct on the first of the two, so a check that reads one
    # invocation is green while the release prefix is written beside the QA one.
    ("QA snapshot uploads again to the release prefix, on a second line", QA, "workflows",
     'python3 .github/scripts/publish_staging.py --prefix maven-qa --version "$VERSION"\n',
     'python3 .github/scripts/publish_staging.py --prefix maven-qa --version "$VERSION"\n'
     '          python3 .github/scripts/publish_staging.py --prefix maven --version "$VERSION"\n'),

    ("QA snapshot uploads again to the release prefix, on the same line", QA, "workflows",
     'python3 .github/scripts/publish_staging.py --prefix maven-qa --version "$VERSION"\n',
     'python3 .github/scripts/publish_staging.py --prefix maven-qa --version "$VERSION" '
     '&& python3 .github/scripts/publish_staging.py --prefix maven --version "$VERSION"\n'),

    # Both prefixes are given to one command, and argparse keeps the last, so the tree goes to /maven
    # while a reader taking the first reports maven-qa and every check on it passes.
    ("QA snapshot gives the release prefix after the QA one, on the same command", QA, "workflows",
     "--prefix maven-qa --version", "--prefix maven-qa --prefix maven --version"),

    # The program is not written down, so neither count sees an uploader: the pattern matches the one
    # file in that directory when the step runs, and the tree goes to /maven.
    ("QA snapshot uploads again to the release prefix, behind a pattern", QA, "workflows",
     'python3 .github/scripts/publish_staging.py --prefix maven-qa --version "$VERSION"\n',
     'python3 .github/scripts/publish_staging.py --prefix maven-qa --version "$VERSION"\n'
     '          python3 .github/scripts/publish_*.py --prefix maven --version "$VERSION"\n'),

    # A wrapper carrying its own options, which the executable-position scan stops on. The mention count
    # is what refuses this, since the second upload still names the script.
    ("QA snapshot uploads again to the release prefix, behind a wrapper with options", QA, "workflows",
     'python3 .github/scripts/publish_staging.py --prefix maven-qa --version "$VERSION"\n',
     'python3 .github/scripts/publish_staging.py --prefix maven-qa --version "$VERSION"\n'
     '          env -i /usr/bin/python3 .github/scripts/publish_staging.py --prefix maven'
     ' --version "$VERSION"\n'),

    # Two wrappers where the reader skipped one, so the program name it lands on is the interpreter and
    # the uploader on that line is not seen at all.
    ("QA snapshot uploads again to the release prefix, behind a second command wrapper", QA, "workflows",
     'python3 .github/scripts/publish_staging.py --prefix maven-qa --version "$VERSION"\n',
     'python3 .github/scripts/publish_staging.py --prefix maven-qa --version "$VERSION"\n'
     '          env python3 .github/scripts/publish_staging.py --prefix maven --version "$VERSION"\n'),

    # A subshell is still a command. A reader that takes the opening bracket for the program name finds
    # no uploader in it and counts one invocation where the shell runs two.
    ("QA snapshot uploads again to the release prefix, inside a subshell", QA, "workflows",
     'python3 .github/scripts/publish_staging.py --prefix maven-qa --version "$VERSION"\n',
     'python3 .github/scripts/publish_staging.py --prefix maven-qa --version "$VERSION" '
     '&& (python3 .github/scripts/publish_staging.py --prefix maven --version "$VERSION")\n'),

    # Nothing is masked in the command: the pipeline reports tee's status, and without pipefail the red
    # suite left of it is dropped. The suite names are all still there.
    ("CI runs its steps without pipefail, so a piped suite reports the pipe", CI, "workflows",
     "defaults:\n  run:\n    shell: bash\n", ""),

    ("QA snapshot runs its steps without pipefail", QA, "workflows",
     "defaults:\n  run:\n    shell: bash\n", ""),

    # The publishing job still serialises, and the check is inside the group with it: a dispatch being
    # checked queues behind one waiting for its reviewer, and a pending one is replaced by the next.
    ("The QA check queues behind a snapshot waiting for its reviewer", QA, "workflows",
     "defaults:\n  run:\n    shell: bash\n",
     "concurrency:\n  group: qa-snapshot\n  cancel-in-progress: false\n\n"
     "defaults:\n  run:\n    shell: bash\n"),

    # Whitespace is what a word-splitting reader separates on, so the operator written against the word
    # beside it stays inside that word and the two commands read as one.
    ("QA snapshot uploads again to the release prefix, behind an operator with no space", QA, "workflows",
     'python3 .github/scripts/publish_staging.py --prefix maven-qa --version "$VERSION"\n',
     'python3 .github/scripts/publish_staging.py --prefix maven-qa --version "$VERSION";'
     'python3 .github/scripts/publish_staging.py --prefix maven --version "$VERSION"\n'),

    ("QA snapshot publishes the committed version, so every build shares one coordinate", QA, "workflows",
     'run: ./gradlew publish -Ppayabli.version="$VERSION"', "run: ./gradlew publish"),

    ("QA snapshot overrides the version with a literal, which shares a coordinate just as well", QA,
     "workflows",
     'run: ./gradlew publish -Ppayabli.version="$VERSION"', "run: ./gradlew publish -Ppayabli.version=0.1.0"),

    # A wrapper carrying its own command, which the executable-position scan stops at. The checked
    # command is untouched and an unstamped publication runs beside it.
    ("QA snapshot publishes the committed version too, inside a wrapper's command", QA, "workflows",
     'run: ./gradlew publish -Ppayabli.version="$VERSION"',
     'run: |\n          ./gradlew publish -Ppayabli.version="$VERSION"\n'
     "          bash -c './gradlew publish'"),

    # The checked command is still there and still correct, and the committed coordinate is published
    # beside the stamped one.
    ("QA snapshot publishes the committed version too, on a second command", QA, "workflows",
     'run: ./gradlew publish -Ppayabli.version="$VERSION"',
     'run: ./gradlew publish -Ppayabli.version="$VERSION" && ./gradlew publish'),

    # The name is the step's own, so a list keyed on PAYABLI_MAVEN does not see it and a non-Gradle step
    # holds the registry credential while every check about which steps hold one stays green.
    ("A non-Gradle QA step is handed the registry credential under another name", QA, "workflows",
     "      - name: Authenticate to AWS\n",
     "      - name: Authenticate to AWS\n        env:\n"
     "          TOKEN: ${{ secrets.PAYABLI_MAVEN_PW_PROD }}\n"),

    # No environment variable is declared at all: the secret is expanded straight into the command line
    # of a step that assumes the publishing role, which a rule reading only `env` cannot see.
    ("A non-Gradle QA step takes the registry credential in its command", QA, "workflows",
     "          AWS_SDK_CDN_ACCOUNT=$(echo \"$ROLE_ARN\" | cut -d: -f5)\n",
     "          AWS_SDK_CDN_ACCOUNT=$(echo \"$ROLE_ARN\" | cut -d: -f5)\n"
     "          echo \"${{ secrets.PAYABLI_MAVEN_PW_PROD }}\" > /dev/null\n"),

    # Index notation rather than a dot, which is the same reach into the same context and carries
    # neither the expected variable name nor the spelling a search for `secrets.` looks for.
    ("A non-Gradle QA step is handed the registry credential by index", QA, "workflows",
     "      - name: Authenticate to AWS\n",
     "      - name: Authenticate to AWS\n        env:\n"
     "          TOKEN: ${{ secrets['PAYABLI_MAVEN_PW_PROD'] }}\n"),

    # The other half of the same rule: the expected name, and no secret referenced anywhere, because the
    # credential is written in by hand.
    ("A non-Gradle QA step carries the registry credential as a literal", QA, "workflows",
     "      - name: Authenticate to AWS\n",
     "      - name: Authenticate to AWS\n        env:\n"
     "          PAYABLI_MAVEN_PASSWORD: written-in-by-hand\n"),

    ("The card reader credential is job-level again, so every step receives it", QA, "workflows",
     "      id-token: write\n    steps:",
     "      id-token: write\n    env:\n      PAYABLI_MAVEN_USER: x\n      PAYABLI_MAVEN_PASSWORD: y\n    steps:"),

    ("A dispatched QA snapshot skips the sample app's suite", QA, "workflows",
     " :taptopay:test :example:test", " :taptopay:test"),

    # Every task name stays exactly where a search for them finds them, as the argument of an echo, and
    # the build runs nothing at all.
    ("A dispatched QA snapshot echoes its suites instead of running them", QA, "workflows",
     "          ./gradlew :core:test :payin:test", "          echo ./gradlew :core:test :payin:test"),

    ("A dispatched QA snapshot skips the convention plugin tests", QA, "workflows",
     "          ./gradlew -p build-logic test\n", ""),

    ("A QA snapshot publishes without running the suites", QA, "workflows",
     "      - name: Unit tests\n        env:\n", "      - name: Unit tests\n        if: false\n        env:\n"),

    ("QA snapshot cannot be dispatched, so no candidate can be cut on demand", QA, "workflows",
     "on:\n  workflow_dispatch:\n", "on:\n"),

    ("A QA snapshot can be dispatched by anyone with write access, with nobody approving it", QA,
     "workflows", "    environment: qa-snapshot\n", ""),

    # The reviewers still approve. The subject is the release environment's, which the snapshot role does
    # not trust, so the publish fails at the assume instead of being gated.
    ("The QA publish runs in the release environment", QA, "workflows",
     "    environment: qa-snapshot\n", "    environment: release\n"),

    ("The QA publish runs through a refused check, a red suite or a failed build", QA, "workflows",
     "    needs: [check, test, build]\n", "    needs: [check, test, build]\n    if: ${{ always() }}\n"),

    ("The QA publish stops waiting for the check", QA, "workflows",
     "    needs: [check, test, build]\n", "    needs: [test, build]\n"),

    ("QA snapshot serialises per ref, so two refs can stamp the same second", QA, "workflows",
     "  group: qa-snapshot\n", "  group: qa-snapshot-${{ github.ref }}\n"),

    # The group is still there and still one across every ref. A newer run now replaces a running one
    # mid-upload, and the keys already written stay written, so a partial tree is stranded under an
    # identifier nothing will complete.
    ("QA snapshot lets a queued run cancel one mid-upload", QA, "workflows",
     "      group: qa-snapshot\n      cancel-in-progress: false\n",
     "      group: qa-snapshot\n      cancel-in-progress: true\n"),

    ("The staging tree is never built", QA, "workflows",
     '      - name: Publish to the staging directory\n        env:\n'
     '          VERSION: ${{ needs.check.outputs.version }}\n'
     '          PAYABLI_MAVEN_USER: ${{ secrets.PAYABLI_MAVEN_US_PROD }}\n'
     '          PAYABLI_MAVEN_PASSWORD: ${{ secrets.PAYABLI_MAVEN_PW_PROD }}\n'
     '        run: ./gradlew publish -Ppayabli.version="$VERSION"\n',
     ''),

    # The one the guard was written for and the one it was never shown refusing: with no block at all,
    # two runs stamp and upload at once, and whichever writes a key first keeps the coordinate.
    ("QA snapshot serialises nothing, because the publish has no group", QA, "workflows",
     "    concurrency:\n      group: qa-snapshot\n      cancel-in-progress: false\n", ""),

    ("QA subject check accepts any subject from this repository", QA, "workflows",
     "EXPECTED: repo:payabli@139794672/sdk-android@1311286517:environment:qa-snapshot",
     "EXPECTED: repo:payabli@139794672/sdk-android@1311286517"),

    # The expected value is right and the comparison is a prefix, so a branch subject the role refuses
    # passes and the assume then fails naming IAM.
    ("QA subject check compares by prefix", QA, "workflows",
     'if [ "$sub" != "$EXPECTED" ]; then', 'if [[ "$sub" != "$EXPECTED"* ]]; then'),

    ("QA check refuses a full SHA and accepts anything else", QA, "workflows",
     'if [[ ! "$COMMIT" =~', 'if [[ "$COMMIT" =~'),

    ("QA check accepts a short SHA, which can resolve to another commit", QA, "workflows",
     "^[0-9a-f]{40}$", "^[0-9a-f]+$"),

    ("QA check accepts a commit other than the branch's head", QA, "workflows",
     'if [ "$GITHUB_SHA" != "$COMMIT" ]; then', 'if [ "$GITHUB_SHA" = "$COMMIT" ] && false; then'),

    ("QA check compares the branch's head with itself rather than with the named commit", QA, "workflows",
     'if [ "$GITHUB_SHA" != "$COMMIT" ]; then', 'if [ "$GITHUB_SHA" != "$GITHUB_SHA" ]; then'),

    ("QA check accepts a dispatch from a tag", QA, "workflows",
     'if [[ "$GITHUB_REF" != refs/heads/* ]]; then', 'if [[ "$GITHUB_REF" == refs/heads/* ]] && false; then'),

    ("QA check accepts a dispatch from main, whose version sorts below what shipped", QA, "workflows",
     'if [ "$GITHUB_REF" = "refs/heads/main" ]; then', 'if [ "$GITHUB_REF" = "refs/heads/main" ] && false; then'),

    ("QA check refuses another branch in place of main", QA, "workflows",
     'if [ "$GITHUB_REF" = "refs/heads/main" ]; then', 'if [ "$GITHUB_REF" = "refs/heads/mainline" ]; then'),

    ("QA check publishes a version at or below the newest release", QA, "workflows",
     '          VERSION: ${{ steps.name.outputs.version }}\n'
     '        run: |\n'
     '          base=${VERSION%-QA.*}\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          if [[ ! "$base" =~ $release ]]; then\n'
     '            echo "::error::payabli.version is \'$base\', not a release version x.y.z."\n'
     '            exit 1\n'
     '          fi\n'
     '          newest=$(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p" | sort -V | tail -n 1)\n'
     '          if [ -n "$newest" ] && [ "$(printf \'%s\\n%s\\n\' "$newest" "$base" | sort -V | tail -n 1)" = "$newest" ]; then\n'
     '            echo "::error::the newest release is $newest, and $VERSION would sort below it in Maven. Set payabli.version on this branch above $newest."\n'
     '            exit 1\n'
     '          fi\n',
     '          VERSION: ${{ steps.name.outputs.version }}\n'
     '        run: |\n'
     '          base=${VERSION%-QA.*}\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          if [[ ! "$base" =~ $release ]]; then\n'
     '            echo "::error::payabli.version is \'$base\', not a release version x.y.z."\n'
     '            exit 1\n'
     '          fi\n'
     '          newest=$(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p" | sort -V | tail -n 1)\n'
     '          if [ -n "$newest" ] && [ "$(printf \'%s\\n%s\\n\' "$newest" "$base" | sort -V | tail -n 1)" = "$newest" ] && false; then\n'
     '            echo "::error::the newest release is $newest, and $VERSION would sort below it in Maven. Set payabli.version on this branch above $newest."\n'
     '            exit 1\n'
     '          fi\n'),

    ("QA check publishes a snapshot of the newest release itself", QA, "workflows",
     '          VERSION: ${{ steps.name.outputs.version }}\n'
     '        run: |\n'
     '          base=${VERSION%-QA.*}\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          if [[ ! "$base" =~ $release ]]; then\n'
     '            echo "::error::payabli.version is \'$base\', not a release version x.y.z."\n'
     '            exit 1\n'
     '          fi\n'
     '          newest=$(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p" | sort -V | tail -n 1)\n'
     '          if [ -n "$newest" ] && [ "$(printf \'%s\\n%s\\n\' "$newest" "$base" | sort -V | tail -n 1)" = "$newest" ]; then\n'
     '            echo "::error::the newest release is $newest, and $VERSION would sort below it in Maven. Set payabli.version on this branch above $newest."\n'
     '            exit 1\n'
     '          fi\n',
     '          VERSION: ${{ steps.name.outputs.version }}\n'
     '        run: |\n'
     '          base=${VERSION%-QA.*}\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          if [[ ! "$base" =~ $release ]]; then\n'
     '            echo "::error::payabli.version is \'$base\', not a release version x.y.z."\n'
     '            exit 1\n'
     '          fi\n'
     '          newest=$(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p" | sort -V | tail -n 1)\n'
     '          if [ -n "$newest" ] && [ "$(printf \'%s\\n%s\\n\' "$newest" "$base" | sort -V | tail -n 1)" != "$base" ]; then\n'
     '            echo "::error::the newest release is $newest, and $VERSION would sort below it in Maven. Set payabli.version on this branch above $newest."\n'
     '            exit 1\n'
     '          fi\n'),

    ("QA check counts a tag that is not a release as the newest", QA, "workflows",
     '          VERSION: ${{ steps.name.outputs.version }}\n'
     '        run: |\n'
     '          base=${VERSION%-QA.*}\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          if [[ ! "$base" =~ $release ]]; then\n'
     '            echo "::error::payabli.version is \'$base\', not a release version x.y.z."\n'
     '            exit 1\n'
     '          fi\n'
     '          newest=$(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p" | sort -V | tail -n 1)\n'
     '          if [ -n "$newest" ] && [ "$(printf \'%s\\n%s\\n\' "$newest" "$base" | sort -V | tail -n 1)" = "$newest" ]; then\n'
     '            echo "::error::the newest release is $newest, and $VERSION would sort below it in Maven. Set payabli.version on this branch above $newest."\n'
     '            exit 1\n'
     '          fi\n',
     '          VERSION: ${{ steps.name.outputs.version }}\n'
     '        run: |\n'
     '          base=${VERSION%-QA.*}\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          if [[ ! "$base" =~ $release ]]; then\n'
     '            echo "::error::payabli.version is \'$base\', not a release version x.y.z."\n'
     '            exit 1\n'
     '          fi\n'
     "          newest=$(git for-each-ref --format='%(refname:strip=2)' refs/tags | sort -V | tail -n 1)\n"
     '          if [ -n "$newest" ] && [ "$(printf \'%s\\n%s\\n\' "$newest" "$base" | sort -V | tail -n 1)" = "$newest" ]; then\n'
     '            echo "::error::the newest release is $newest, and $VERSION would sort below it in Maven. Set payabli.version on this branch above $newest."\n'
     '            exit 1\n'
     '          fi\n'),

    ("QA check compares a version that is not a plain x.y.z", QA, "workflows",
     '          VERSION: ${{ steps.name.outputs.version }}\n'
     '        run: |\n'
     '          base=${VERSION%-QA.*}\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          if [[ ! "$base" =~ $release ]]; then\n'
     '            echo "::error::payabli.version is \'$base\', not a release version x.y.z."\n'
     '            exit 1\n'
     '          fi\n'
     '          newest=$(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p" | sort -V | tail -n 1)\n'
     '          if [ -n "$newest" ] && [ "$(printf \'%s\\n%s\\n\' "$newest" "$base" | sort -V | tail -n 1)" = "$newest" ]; then\n'
     '            echo "::error::the newest release is $newest, and $VERSION would sort below it in Maven. Set payabli.version on this branch above $newest."\n'
     '            exit 1\n'
     '          fi\n',
     '          VERSION: ${{ steps.name.outputs.version }}\n'
     '        run: |\n'
     '          base=${VERSION%-QA.*}\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          if [[ ! "$base" =~ $release ]] && false; then\n'
     '            echo "::error::payabli.version is \'$base\', not a release version x.y.z."\n'
     '            exit 1\n'
     '          fi\n'
     '          newest=$(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p" | sort -V | tail -n 1)\n'
     '          if [ -n "$newest" ] && [ "$(printf \'%s\\n%s\\n\' "$newest" "$base" | sort -V | tail -n 1)" = "$newest" ]; then\n'
     '            echo "::error::the newest release is $newest, and $VERSION would sort below it in Maven. Set payabli.version on this branch above $newest."\n'
     '            exit 1\n'
     '          fi\n'),

    ("QA check strips every QA qualifier, so one already in payabli.version passes", QA, "workflows",
     '          VERSION: ${{ steps.name.outputs.version }}\n'
     '        run: |\n'
     '          base=${VERSION%-QA.*}\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          if [[ ! "$base" =~ $release ]]; then\n'
     '            echo "::error::payabli.version is \'$base\', not a release version x.y.z."\n'
     '            exit 1\n'
     '          fi\n'
     '          newest=$(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p" | sort -V | tail -n 1)\n'
     '          if [ -n "$newest" ] && [ "$(printf \'%s\\n%s\\n\' "$newest" "$base" | sort -V | tail -n 1)" = "$newest" ]; then\n'
     '            echo "::error::the newest release is $newest, and $VERSION would sort below it in Maven. Set payabli.version on this branch above $newest."\n'
     '            exit 1\n'
     '          fi\n',
     '          VERSION: ${{ steps.name.outputs.version }}\n'
     '        run: |\n'
     '          base=${VERSION%%-QA.*}\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          if [[ ! "$base" =~ $release ]]; then\n'
     '            echo "::error::payabli.version is \'$base\', not a release version x.y.z."\n'
     '            exit 1\n'
     '          fi\n'
     '          newest=$(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p" | sort -V | tail -n 1)\n'
     '          if [ -n "$newest" ] && [ "$(printf \'%s\\n%s\\n\' "$newest" "$base" | sort -V | tail -n 1)" = "$newest" ]; then\n'
     '            echo "::error::the newest release is $newest, and $VERSION would sort below it in Maven. Set payabli.version on this branch above $newest."\n'
     '            exit 1\n'
     '          fi\n'),

    ("QA check compares versions as text, so 0.10.0 sorts below 0.2.0", QA, "workflows",
     '          VERSION: ${{ steps.name.outputs.version }}\n'
     '        run: |\n'
     '          base=${VERSION%-QA.*}\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          if [[ ! "$base" =~ $release ]]; then\n'
     '            echo "::error::payabli.version is \'$base\', not a release version x.y.z."\n'
     '            exit 1\n'
     '          fi\n'
     '          newest=$(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p" | sort -V | tail -n 1)\n'
     '          if [ -n "$newest" ] && [ "$(printf \'%s\\n%s\\n\' "$newest" "$base" | sort -V | tail -n 1)" = "$newest" ]; then\n'
     '            echo "::error::the newest release is $newest, and $VERSION would sort below it in Maven. Set payabli.version on this branch above $newest."\n'
     '            exit 1\n'
     '          fi\n',
     '          VERSION: ${{ steps.name.outputs.version }}\n'
     '        run: |\n'
     '          base=${VERSION%-QA.*}\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          if [[ ! "$base" =~ $release ]]; then\n'
     '            echo "::error::payabli.version is \'$base\', not a release version x.y.z."\n'
     '            exit 1\n'
     '          fi\n'
     '          newest=$(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p" | sort -V | tail -n 1)\n'
     '          if [ -n "$newest" ] && [ "$(printf \'%s\\n%s\\n\' "$newest" "$base" | sort | tail -n 1)" = "$newest" ]; then\n'
     '            echo "::error::the newest release is $newest, and $VERSION would sort below it in Maven. Set payabli.version on this branch above $newest."\n'
     '            exit 1\n'
     '          fi\n'),

    ("QA check picks the newest release as text, so 0.9.0 outranks 0.10.0", QA, "workflows",
     '          VERSION: ${{ steps.name.outputs.version }}\n'
     '        run: |\n'
     '          base=${VERSION%-QA.*}\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          if [[ ! "$base" =~ $release ]]; then\n'
     '            echo "::error::payabli.version is \'$base\', not a release version x.y.z."\n'
     '            exit 1\n'
     '          fi\n'
     '          newest=$(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p" | sort -V | tail -n 1)\n'
     '          if [ -n "$newest" ] && [ "$(printf \'%s\\n%s\\n\' "$newest" "$base" | sort -V | tail -n 1)" = "$newest" ]; then\n'
     '            echo "::error::the newest release is $newest, and $VERSION would sort below it in Maven. Set payabli.version on this branch above $newest."\n'
     '            exit 1\n'
     '          fi\n',
     '          VERSION: ${{ steps.name.outputs.version }}\n'
     '        run: |\n'
     '          base=${VERSION%-QA.*}\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          if [[ ! "$base" =~ $release ]]; then\n'
     '            echo "::error::payabli.version is \'$base\', not a release version x.y.z."\n'
     '            exit 1\n'
     '          fi\n'
     '          newest=$(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p" | sort | tail -n 1)\n'
     '          if [ -n "$newest" ] && [ "$(printf \'%s\\n%s\\n\' "$newest" "$base" | sort -V | tail -n 1)" = "$newest" ]; then\n'
     '            echo "::error::the newest release is $newest, and $VERSION would sort below it in Maven. Set payabli.version on this branch above $newest."\n'
     '            exit 1\n'
     '          fi\n'),

    ("QA publish uploads without checking the version again after the approval", QA, "workflows",
     "      - name: Check again that the version is above the newest release\n",
     "      - name: Check the version again, renamed out of reach\n"),

    ("QA publish checks again against a version other than the one the check named", QA, "workflows",
     "      - name: Check again that the version is above the newest release\n        env:\n"
     "          VERSION: ${{ needs.check.outputs.version }}\n",
     "      - name: Check again that the version is above the newest release\n        env:\n"
     "          VERSION: 9.9.9-QA.20260101000000\n"),

    ("QA publish checks again against no tag, fetching none", QA, "workflows",
     "      - uses: actions/checkout@PIN\n        with:\n          fetch-depth: 0\n          persist-credentials: false\n",
     "      - uses: actions/checkout@PIN\n        with:\n          persist-credentials: false\n"),

    ("QA check compares against no tag, fetching none", QA, "workflows",
     "          ref: ${{ inputs.commit }}\n          fetch-depth: 0\n", "          ref: ${{ inputs.commit }}\n"),

    ("QA check publishes the branch's head as the commit", QA, "workflows",
     "      commit: ${{ inputs.commit }}\n", "      commit: ${{ github.sha }}\n"),

    ("QA check reads the version at another commit", QA, "workflows",
     "          ref: ${{ inputs.commit }}\n", "          ref: main\n"),

    ("QA check is granted the publishing token", QA, "workflows",
     "      cancel-in-progress: false\n    permissions:\n      contents: read\n    outputs:",
     "      cancel-in-progress: false\n    permissions:\n      contents: read\n      id-token: write\n    outputs:"),

    ("QA upload is block-buffered, so a cancelled one logs nothing", QA, "workflows",
     '          PYTHONUNBUFFERED: "1"\n', ""),

    ("QA stamp taken in local time, so it stops sorting across a DST change", QA, "workflows",
     "stamp=$(date -u +%Y%m%d%H%M%S)", "stamp=$(date +%d%m%y%H%M%S)"),

    # Second precision is the ruled format, so taking the stamp one run at a time, and holding the slot
    # past the second, is what keeps two runs from building two trees under one identifier.
    ("QA stamp is taken in the publish's group, behind a run waiting for its reviewer", QA, "workflows",
     "      group: qa-snapshot-stamp\n", "      group: qa-snapshot\n"),

    ("QA stamp lets a queued run cancel the one stamping", QA, "workflows",
     "      group: qa-snapshot-stamp\n      cancel-in-progress: false\n",
     "      group: qa-snapshot-stamp\n      cancel-in-progress: true\n"),

    ("QA stamp is taken by every run at once", QA, "workflows",
     "    concurrency:\n      group: qa-snapshot-stamp\n      cancel-in-progress: false\n", ""),

    ("QA stamp releases the slot within the second it stamped", QA, "workflows",
     "          for _ in 1 2 3 4 5 6 7 8 9 10; do\n"
     "            if [ \"$(date -u +%Y%m%d%H%M%S)\" != \"$stamp\" ]; then\n"
     "              break\n            fi\n            sleep 0.2\n          done\n", ""),

    ("QA build is handed a literal version rather than the check's stamp", QA, "workflows",
     "          VERSION: ${{ needs.check.outputs.version }}\n          PAYABLI_MAVEN_USER",
     "          VERSION: 0.0.2-QA.20260101000000\n          PAYABLI_MAVEN_USER"),

    ("QA role ARN masked as a secret, making every AccessDenied unreadable", QA, "workflows",
     "role-to-assume: ${{ vars.AWS_MAVEN_QA_PUBLISH_ROLE_ARN }}",
     "role-to-assume: ${{ secrets.AWS_MAVEN_QA_PUBLISH_ROLE_ARN }}"),

    ("QA snapshot drops the OIDC subject check, so a moved setting reads as an IAM fault", QA, "workflows",
     '"$ACTIONS_ID_TOKEN_REQUEST_URL&audience=sts.amazonaws.com" |', '"" |'),
    ("Thread reply posted without thread_ts", POSTER, "poster",
     '"thread_ts": thread_ts,', '"_thread_ts_removed": thread_ts,'),

    ("Green fallback runs the red-only commit lookup again", POSTER, "poster",
     "None if green else commits_since_last_green()", "commits_since_last_green()"),

    ("A failed sweep counted as a successful reset again", POSTER, "poster",
     "    if not cancel_stale_switches(token, channel, keep=armed[0], keep_post_at=armed[1], marker=marker):",
     "    if cancel_stale_switches(token, channel, keep=armed[0], keep_post_at=armed[1], marker=marker) "
     "and False:"),

    ("Green fallback re-arms after posting, duplicating the alarm", POSTER, "poster",
     "    if owns_liveness_switch() and not green:", "    if owns_liveness_switch():"),

    ("Alarm blames Actions minutes again, which cannot happen on a public repo", POSTER, "poster",
     '"3. the Actions service itself is healthy, at <https://www.githubstatus.com|githubstatus.com>"',
     '"3. Actions minutes have not run out"'),

    # Paging. The cursor is read but never sent, so page two is requested as page one forever: the
    # cap stops it spinning, which is what makes this a silent wrong answer rather than a hang.
    ("Cursor read but never sent, so paging re-reads page one", POSTER, "poster",
     '        if cursor:\n            params["cursor"] = cursor',
     '        if False:\n            params["cursor"] = cursor'),

    ("Exhausted sweep truncates silently instead of warning", POSTER, "poster",
     '    warn(f"More than {MAX_SWITCH_PAGES} pages of scheduled messages are pending, so the oldest alarms were "',
     '    _suppressed = (f"More than {MAX_SWITCH_PAGES} pages are pending, "'),

    # Anchor re-pointed once a comment came to sit between the guard and its return.
    ("Thread posted even when the parent post failed", POSTER, "poster",
     "    if parent is None or not parent.get(\"ok\"):\n        # Deliberately not reset here.",
     "    if parent is None:\n        # Deliberately not reset here."),

    ("mrkdwn escaping made a no-op", POSTER, "poster",
     'escaped = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")',
     "escaped = text"),

    ("Truncation loop removed, so the block limit is ignored", POSTER, "poster",
     "        if len(text) <= SLACK_BLOCK_LIMIT or not entries:\n            break",
     "        break"),

    ("Absent credentials no longer skip", POSTER, "poster",
     "    if not token or not channel:", "    if False:"),

    # Anchor re-pointed three times now: the reset moved below the guard, then gained a `not green` condition.
    # It anchors on the guard's own return, identified by the reset that follows it.
    ("A Slack failure fails the step instead of warning", POSTER, "poster",
     "        return 0\n    if owns_liveness_switch() and not green:",
     "        return 1\n    if owns_liveness_switch() and not green:"),

    ("Culprit mentions default to on", POSTER, "poster",
     'mention = os.environ.get("SLACK_MENTION_CULPRITS", "").strip().lower() == "true"',
     "mention = True"),

    # Anchor follows the cells refactor; the old one pointed at a line that no longer exists,
    # which the runner reported as invalid rather than passing it off as caught.
    ("An unwritten coverage report reported as 'no classes yet'", POSTER, "poster",
     '                cells.append((name, "no report written", True))',
     '                cells.append((name, "no classes yet", True))'),

    ("Attributions on one commit no longer merged", POSTER, "poster",
     "    for commit, whats in merge_by_commit(failure[\"culprits\"]):",
     "    for commit, whats in [(c, [c['what']]) for c in failure['culprits']]:"),

    ("A culprit that was already green is blamed again", POSTER, "poster",
     "    return not any(full.startswith(short) for full in shas)",
     "    return False and any(full.startswith(short) for full in shas)"),

    ("A truncated compare read as a complete one, so every culprit looks unchanged", POSTER, "poster",
     "    return shas if len(shas) == total else None", "    return shas"),

    ("Thread reply no longer told which commits were already green", POSTER, "poster",
     "        detail = thread_blocks(facts, token, mention, since_green)",
     "        detail = thread_blocks(facts, token, mention)"),

    # The conflation the second review round found: an empty comparison read as an impossible one, which put
    # the blame back on exactly the two cases that prove nobody is to blame.
    ("An empty comparison read as an unknown one, so a re-run gets blamed", POSTER, "poster",
     "    if shas is None or not short:", "    if not shas or not short:"),

    ("A re-run of the green commit treated as an unknown comparison", POSTER, "poster",
     '        return {**facts, "count": 0, "shas": [], "empty": True}\n\n    compared = github_get',
     "        return None\n\n    compared = github_get"),

    ("A checkout behind the green baseline treated as an unknown comparison", POSTER, "poster",
     '    if status in ("behind", "identical"):\n        return {**facts, "count": 0, "shas": [], "empty": True}',
     '    if status in ("behind", "identical"):\n        return None'),

    ("Summary renders a range for a comparison that came out empty", POSTER, "poster",
     '    if since_green and not since_green.get("empty"):', "    if since_green:"),

    ("No-report message drops the platform name", POSTER, "poster",
     '"text": {"type": "mrkdwn", "text": f"{icon} *{platform} · Nightly · no report*\\n{cause}"}}',
     '"text": {"type": "mrkdwn", "text": f"{icon} *Nightly · no report*\\n{cause}"}}'),

    ("Mention lookup budget removed", POSTER, "poster",
     "    deadline = time.monotonic() + LOOKUP_BUDGET_SECONDS if mention else None",
     "    deadline = None"),

    ("Slack link promises a full trace again", POSTER, "poster",
     "<{run_url}|stack trace>", "<{run_url}|full trace>"),

    # C21. The sample app's report is under its `cardPresent` variant; read as a library's, it is never found and
    # the summary says the module went unmeasured.
    ("The sample app's coverage is read where no variant writes it", COLLECTOR, "collector",
     'COVERAGE_REPORTS = {"example": "build/reports/coverage/test/cardPresent/debug/report.xml"}',
     'COVERAGE_REPORTS = {}'),

    ("Trace truncation keeps only the head", COLLECTOR, "collector",
     "    return (\n        trace[:head]",
     "    return (\n        trace[:MAX_TRACE_CHARS] + \"\" if True else trace[:head]"),

    ("Summary budget counted in characters, not bytes", COLLECTOR, "collector",
     '    return len(text.encode("utf-8"))', "    return len(text)"),

    # Anchor widened once reset_liveness_switch also called trusted_run_links(), so the bare line is
    # no longer unique and the runner reported it rather than silently patching the wrong site.
    ("Run URLs trusted from the artifact again", POSTER, "poster",
     "    run = trusted_run_links()\n    trail = f\"<{run['url']}|Open the run>\"",
     "    run = facts[\"run\"]\n    trail = f\"<{run['url']}|Open the run>\""),

    ("Notification fallback rendered unescaped", POSTER, "poster",
     '    return blocks, f"{mrkdwn(facts[\'platform\'])} {verdict.lower()}: {suite_text}"',
     '    return blocks, f"{facts[\'platform\']} {verdict.lower()}: {suite_text}"'),

    ("Verdict trusted from the artifact, not reconciled", POSTER, "poster",
     "    red = claimed_red or unfinished", "    red = claimed_red"),

    ("Coverage label rendered unescaped", POSTER, "poster",
     '        lines.append(f"*Coverage ({safe_label})* {measured}")',
     '        lines.append(f"*Coverage ({label})* {measured}")'),

    ("Malformed facts no longer gated on shape", POSTER, "poster",
     "    if not isinstance(raw, dict):", "    if False:"),

    ("Attribution unbounded again", COLLECTOR, "collector",
     "    for failure in all_failures[:MAX_ATTRIBUTED_FAILURES]:",
     "    for failure in all_failures:"),

    # The per-variant check, reduced to the module-wide glob it replaced. One flavor's results then cover a
    # flavor that stopped running, the suite total is never zero, and a whole tier goes missing green.
    ("The variant is ignored, so one flavor's results cover a flavor that stopped", COLLECTOR, "collector",
     '            if parse_results([results.format(module=module, variant=variant or "**")])[0] == 0:',
     '            if parse_results([results.format(module=module, variant="**")])[0] == 0:'),

    # The other direction, and the one a red verdict alone cannot tell apart: a path that matches nothing
    # reads as every variant being silent, which is red for a reason that has nothing to do with a flavor
    # stopping. Only the label distinguishes them, which is why C22 asserts what it names.
    ("Every variant path matches nothing, so a broken path reads as a silent flavor", COLLECTOR, "collector",
     "connected/{variant}/TEST-*.xml", "connected/nowhere/{variant}/TEST-*.xml"),

    ("Coverage phrases repeated per module again", POSTER, "poster",
     "            if shareable:\n                rendered.append(\", \".join(names) + f\" {phrase}\")\n            else:\n                rendered.extend(f\"{name} {phrase}\" for name in names)",
     "            rendered.extend(f\"{name} {phrase}\" for name in names)"),

    ("Coverage grouping reorders modules by state", POSTER, "poster",
     "        for (shareable, phrase), run in itertools.groupby(cells, key=lambda cell: (cell[2], cell[1])):",
     "        for (shareable, phrase), run in itertools.groupby(sorted(cells, key=lambda c: c[1]), key=lambda cell: (cell[2], cell[1])):"),

    ("Green posts to the channel again", POSTER, "poster",
     '    green = facts is not None and facts["verdict"] != "red" and job_result == "success"',
     "    green = False"),

    # Returns None rather than a bare return, because arm_liveness_switch now returns a tuple and the
    # caller unpacks it: a bare return made the harness crash instead of reporting a caught break.
    ("Liveness switch never armed", POSTER, "poster",
     "    post_at = int(time.time()) + SWITCH_HOURS * 3600",
     "    return None\n    post_at = int(time.time()) + SWITCH_HOURS * 3600"),

    # Anchor re-pointed once the loop body gained a post_at filter below this line.
    ("Previous alarm never cancelled, so duplicates accumulate", POSTER, "poster",
     '        message_id = message.get("id")', "        message_id = None"),

    ("Liveness window tightened below the measured schedule delay", POSTER, "poster",
     "SWITCH_HOURS = 26", "SWITCH_HOURS = 24"),

    ("Scheduled alarm given a metadata parameter, which stops it posting", POSTER, "poster",
     '        "unfurl_links": False,',
     '        "unfurl_links": False,\n        "metadata": {"event_type": "x", "event_payload": {}},'),

    ("Any run may reset the liveness switch again", POSTER, "poster",
     '    return os.environ.get("LIVENESS_OWNER", "").strip().lower() == "true"',
     "    return True"),

    ("Liveness marker no longer scoped per platform", POSTER, "poster",
     '    return f"nightly-liveness:{platform_name()}"', '    return "nightly-liveness"'),

    ("Stack traces written to the job summary unescaped", COLLECTOR, "collector",
     'f"<pre>{html.escape(trace)}</pre>\\n\\n</details>\\n\\n"',
     'f"<pre>{trace}</pre>\\n\\n</details>\\n\\n"'),

    ("A suite that wrote no results counted as green", COLLECTOR, "collector",
     '    unit_missing = unit_step == "success" and (unit_total == 0 or bool(unit_silent))',
     "    unit_missing = False"),

    ("An instrumented module that wrote no results hidden by its sibling", COLLECTOR, "collector",
     "    inst_missing = inst_step == \"success\" and (inst_total == 0 or bool(inst_silent))",
     "    inst_missing = inst_step == \"success\" and inst_total == 0"),

    ("Verdict no longer published for the gate", COLLECTOR, "collector",
     'handle.write(f"verdict={\'red\' if red else \'green\'}\\n")',
     'handle.write("")'),

    # The live workflows. Each of these is a change that would read as reasonable on its own and would hand a
    # client credential somewhere it does not belong.
    ("A pull request can trigger the qa live run, so a fork reaches the secrets", LIVE_QA, "workflows",
     "on:\n  workflow_dispatch:", "on:\n  pull_request:\n  workflow_dispatch:"),

    ("pull_request_target on the sandbox live run, which runs with the base repo's secrets",
     LIVE_SANDBOX, "workflows",
     "on:\n  workflow_dispatch:", "on:\n  pull_request_target:\n  workflow_dispatch:"),

    # The scanner's configuration is main's. Each of these hands a branch the file that can run a binary
    # beside SONAR_TOKEN again.
    # The artifacts come from the pull request's own CI. Each of these lets one reach `.git` or the configuration.
    ("Sonar reads main's configuration after an artifact has arrived", SONAR, "workflows",
     '      # The scanner\'s configuration is main\'s, never the analysed revision\'s: a branch could set a property that\n      # runs a binary of its own beside SONAR_TOKEN. `github.sha` is the main commit this workflow was read from,\n      # read before any artifact arrives and with replace refs off. The scanner also loads each module\'s copy.\n      - name: Take the configuration from main\n        env:\n          MAIN_SHA: ${{ github.sha }}\n        run: |\n          git --no-replace-objects show "$MAIN_SHA:sonar-project.properties" > "$RUNNER_TEMP/sonar-project.properties"\n          find . -name sonar-project.properties -not -path \'*/.git/*\' -delete\n\n      # The pull request\'s own CI built these, so they unpack outside the workspace, where nothing in them can\n      # reach `.git` or a configuration file, and only module reports and classes are copied in.\n      - name: Download the reports\n        uses: actions/download-artifact@PIN\n        with:\n          name: reports\n          path: ${{ runner.temp }}/artifacts\n          run-id: ${{ github.event.workflow_run.id }}\n          github-token: ${{ secrets.GITHUB_TOKEN }}\n\n',
     '      # The pull request\'s own CI built these, so they unpack outside the workspace, where nothing in them can\n      # reach `.git` or a configuration file, and only module reports and classes are copied in.\n      - name: Download the reports\n        uses: actions/download-artifact@PIN\n        with:\n          name: reports\n          path: ${{ runner.temp }}/artifacts\n          run-id: ${{ github.event.workflow_run.id }}\n          github-token: ${{ secrets.GITHUB_TOKEN }}\n\n      # The scanner\'s configuration is main\'s, never the analysed revision\'s: a branch could set a property that\n      # runs a binary of its own beside SONAR_TOKEN. `github.sha` is the main commit this workflow was read from,\n      # read before any artifact arrives and with replace refs off. The scanner also loads each module\'s copy.\n      - name: Take the configuration from main\n        env:\n          MAIN_SHA: ${{ github.sha }}\n        run: |\n          git --no-replace-objects show "$MAIN_SHA:sonar-project.properties" > "$RUNNER_TEMP/sonar-project.properties"\n          find . -name sonar-project.properties -not -path \'*/.git/*\' -delete\n\n'),

    ("Sonar unpacks the reports into the workspace again", SONAR, "workflows",
     "          name: reports\n          path: ${{ runner.temp }}/artifacts\n",
     "          name: reports\n"),

    ("Sonar honours replace refs when it reads main's configuration", SONAR, "workflows",
     "git --no-replace-objects show", "git show"),

    ("Sonar takes in an artifact's symbolic links", SONAR, "workflows",
     '          if [ -n "$(find "$STAGED" -type l -print -quit)" ]; then\n'
     '            echo "::error::an artifact carries a symbolic link"\n'
     '            exit 1\n'
     '          fi\n', ""),

    ("Sonar copies through a symbolic link the checkout carries", SONAR, "workflows",
     '          if [ -n "$(find "$GITHUB_WORKSPACE" -path "$GITHUB_WORKSPACE/.git" -prune -o -type l -print -quit)" ]; then\n'
     '            echo "::error::the checkout carries a symbolic link"\n'
     '            exit 1\n'
     '          fi\n', ""),

    ("Sonar copies in any path an artifact carries", SONAR, "workflows",
     "^[A-Za-z0-9_-]+/build/(reports|intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes)/ ]]",
     ". ]]"),

    ("Sonar reads the analysed revision's configuration, not main's", SONAR, "workflows",
     "          MAIN_SHA: ${{ github.sha }}\n",
     "          MAIN_SHA: ${{ github.event.workflow_run.head_sha }}\n"),

    ("Sonar leaves the branch's module configuration files in place", SONAR, "workflows",
     "          find . -name sonar-project.properties -not -path '*/.git/*' -delete\n", ""),

    ("Sonar stops pointing the scanner at main's configuration", SONAR, "workflows",
     '          trusted="$trusted -Dproject.settings=$RUNNER_TEMP/sonar-project.properties"\n', ""),

    ("Sonar writes main's configuration into the workspace, where the branch's checkout lives", SONAR, "workflows",
     'git --no-replace-objects show "$MAIN_SHA:sonar-project.properties" > "$RUNNER_TEMP/sonar-project.properties"',
     'git --no-replace-objects show "$MAIN_SHA:sonar-project.properties" > "./main-sonar-project.properties"'),

    ("The emulator step is handed the client secret again", LIVE_FLOWS, "workflows",
     "          PAYABLI_LIVETEST_TOKEN_HOST: 10.0.2.2:8787",
     "          PAYABLI_LIVETEST_TOKEN_HOST: 10.0.2.2:8787\n"
     "          PAYABLI_LIVETEST_CLIENT_SECRET: ${{ secrets[format('PAYABLI_CLIENT_SECRET_{0}', inputs.secrets-suffix)] }}"),

    # Only the other half of the credential. Worth its own row because a check written for the secret alone
    # passes this, which is what the review found.
    ("The emulator step is handed the client id, and only that", LIVE_FLOWS, "workflows",
     "          PAYABLI_LIVETEST_TOKEN_HOST: 10.0.2.2:8787",
     "          PAYABLI_LIVETEST_TOKEN_HOST: 10.0.2.2:8787\n"
     "          PAYABLI_LIVETEST_CLIENT_ID: ${{ secrets[format('PAYABLI_CLIENT_ID_{0}', inputs.secrets-suffix)] }}"),

    ("The token host is dropped, so the tests fall back to the compiled-in address", LIVE_FLOWS, "workflows",
     "          PAYABLI_LIVETEST_TOKEN_HOST: 10.0.2.2:8787",
     "          PAYABLI_LIVETEST_TOKEN_HOST_DISABLED: 10.0.2.2:8787"),

    ("A live setting is passed as a gradle argument, putting it in a command line", LIVE_FLOWS, "workflows",
     WALKTHROUGH_COMMAND,
     "            ./gradlew :example:connectedCardNotPresentDebugAndroidTest "
     "-Ppayabli.sampleWalkthrough=true "
     "-Ppayabli.liveTest.entryPoint=\"$PAYABLI_LIVETEST_ENTRY_POINT\""),

    # The guard that keeps the run's verdict and the channel's from disagreeing. Dropping a module from it is
    # how one silent suite gets hidden by the other's results.
    ("The results guard stops naming the sample app", LIVE_FLOWS, "workflows",
     "          INSTRUMENTED_MODULES: payin example", "          INSTRUMENTED_MODULES: payin"),

    # A module the instrumented step does not run. The step runs :core and :payin only, so naming any
    # third module puts the value and the tasks out of agreement, and a green nightly would go red for a
    # tier nobody asked to produce anything.
    ("The nightly names a module the instrumented step does not run", NIGHTLY, "workflows",
     INSTRUMENTED_MODULES_LINE,
     "          INSTRUMENTED_MODULES: core,payin,example"),

    # The same disagreement from the other side. A module dropped from the value is checked by nothing, so
    # it can go silent under a sibling's results with nothing about the remaining entries looking wrong.
    ("The nightly stops naming a module the instrumented step runs", NIGHTLY, "workflows",
     INSTRUMENTED_MODULES_LINE,
     "          INSTRUMENTED_MODULES: payin"),

    # **Two cases were removed here, and W10's shape checks are vacuous until they come back.** They broke
    # the results-directory form — `example:withTelemetryDebug`, the value that shipped on 2026-08-27 and
    # left the nightly red for fourteen nights while its tests passed, and `example:release/...`, a well
    # formed path naming a build type the step does not run. Both need a flavored module in the value to
    # break, and no module has flavors. :example could not be named in any case: it depends on :taptopay,
    # whose native library is arm64 only, so its test APK cannot install on the x86_64 emulator this job
    # uses. W10 still carries the shape checks and nothing now proves they are not vacuous, which is the
    # pair this file exists to keep.
    # Restore both cases in the same change that names a flavored module in INSTRUMENTED_MODULES.

    # Substitution happens before the script runs, so the guard inside the script cannot see the value that
    # replaced it. This is the form the file used to carry.
    ("The environment is interpolated into the script instead of reaching it as a variable", LIVE_FLOWS,
     "workflows", '          case "$ENVIRONMENT" in', '          case "${{ inputs.environment }}" in'),

    # The action splits the script on newlines, so a continuation is not one. Both halves of the split are
    # broken and neither says so: the command loses its arguments and the arguments become a command.
    ("The emulator script is written with a line continuation again", LIVE_FLOWS, "workflows",
     WALKTHROUGH_COMMAND,
     "            ./gradlew \\\n"
     "              :example:connectedCardNotPresentDebugAndroidTest "
     "-Ppayabli.sampleWalkthrough=true -Ppayabli.demo.prefill=true"),

    # The origin an environment outside the checkout arrives by. Written in the file it is the address this
    # repository exists not to carry; dropped, the run authenticates against whatever the fallback names.
    ("The qa caller writes its origin into the public repository", LIVE_QA, "workflows",
     "      api-origin: ${{ vars.PAYABLI_API_BASE_URL_QA }}",
     "      api-origin: https://api-qa.payabli.com"),

    ("The qa caller takes its origin from a secret, where an address cannot be reviewed", LIVE_QA,
     "workflows", "      api-origin: ${{ vars.PAYABLI_API_BASE_URL_QA }}",
     "      api-origin: ${{ secrets.PAYABLI_API_BASE_URL_QA }}"),

    ("The qa caller stops carrying an origin, so its environment falls back", LIVE_QA, "workflows",
     "      api-origin: ${{ vars.PAYABLI_API_BASE_URL_QA }}",
     "      # api-origin: ${{ vars.PAYABLI_API_BASE_URL_QA }}"),

    ("The run's environment is not added to the SDK, so the sample and the token server disagree",
     LIVE_FLOWS, "workflows",
     "          PAYABLI_SDK_EXTRAENVIRONMENTS: >-",
     "          PAYABLI_SDK_EXTRAENVIRONMENTS_DISABLED: >-"),

    # The guard reads as if it closes the case wherever it sits, so its position is the thing to mutate.
    ("The production refusal moves below the branch that reads the origin", LIVE_FLOWS, "workflows",
     '          if [ "$ENVIRONMENT" = production ]; then\n'
     "            echo \"::error::production is not run by this workflow\"\n"
     "            exit 1\n"
     "          fi\n",
     ""),

    ("The token server starts with whatever the caller passed, empty or not", LIVE_FLOWS, "workflows",
     "            if [ -z \"${!name}\" ]; then\n", "            if false; then\n"),

    ("The token server refuses every run, set or not", LIVE_FLOWS, "workflows",
     "            if [ -z \"${!name}\" ]; then\n", "            if true; then\n"),

    ("The token server stops checking the entry point it was passed", LIVE_FLOWS, "workflows",
     "          for name in PAYABLI_CLIENT_ID PAYABLI_CLIENT_SECRET PAYABLI_ENTRY; do\n",
     "          for name in PAYABLI_CLIENT_ID PAYABLI_CLIENT_SECRET; do\n"),

    ("The allow-list keeps the origin's port, which matches no hostname the server compares", LIVE_FLOWS,
     "workflows",
     '            export PAYABLI_ALLOWED_API_HOSTS="${authority%%:*}"',
     '            export PAYABLI_ALLOWED_API_HOSTS="$authority"'),

    ("The sample app is not offered the run's environment", LIVE_FLOWS, "workflows",
     "          PAYABLI_DEMO_EXTRAENVIRONMENTS: ${{ inputs.environment }}",
     "          PAYABLI_DEMO_EXTRAENVIRONMENTS:"),

    # Named as text on the line rather than run. A check that only looks for `./gradlew` somewhere in the
    # line passes on this, and the step goes green having run no suite at all.
    ("The live script prints its command instead of running it", LIVE_FLOWS, "workflows",
     "            ./gradlew :payin:connectedAndroidTest -Pandroid.testInstrumentationRunnerArguments.class="
     "com.payabli.sdk.payin.payment.PayInLiveFlowsInstrumentedTest",
     "            echo ./gradlew :payin:connectedAndroidTest "
     "-Pandroid.testInstrumentationRunnerArguments.class="
     "com.payabli.sdk.payin.payment.PayInLiveFlowsInstrumentedTest"),

    ("The pay-in suite loses its class filter and runs the whole instrumented suite", LIVE_FLOWS, "workflows",
     "            ./gradlew :payin:connectedAndroidTest -Pandroid.testInstrumentationRunnerArguments.class="
     "com.payabli.sdk.payin.payment.PayInLiveFlowsInstrumentedTest",
     "            ./gradlew :payin:connectedAndroidTest\n"
     "            -Pandroid.testInstrumentationRunnerArguments.class="
     "com.payabli.sdk.payin.payment.PayInLiveFlowsInstrumentedTest"),

    # The live reporter's liveness alarm. Going quiet on green is only safe because the alarm exists, so each
    # of these turns the quiet back into the unmonitored silence it replaced, and none of them is visible in
    # the channel until the day something stops running.
    ("The live reporter posts on green again, so the channel stops being read", LIVE_POSTER, "live",
     "    if not red and reset_liveness_switch(token, channel, marker=marker, subject=subject):",
     "    if False:"),

    ("The live reporter stops arming its alarm, leaving silence unmonitored", LIVE_POSTER, "live",
     "    if red and owns_liveness_switch():", "    if False:"),

    # Slack renders `blocks` and keeps `text` for the notification, so an icon in `text` alone never reaches
    # the channel. This is the form the file carried: red and green posts arrived identical, and ten daily
    # failures read as a routine status line.
    ("The verdict icon is left in the notification fallback only", LIVE_POSTER, "live",
     '    blocks = [{"type": "section", "text": {"type": "mrkdwn", "text": f"{icon} *{mrkdwn(headline)}*"}}]',
     '    blocks = [{"type": "section", "text": {"type": "mrkdwn", "text": f"*{mrkdwn(headline)}*"}}]'),

    # The order that shipped. A job dying before any flow ran wrote no results because it died, so testing
    # the absent artifact first announces the artifact and never the cause.
    ("The absent artifact is announced ahead of the job that caused it", LIVE_POSTER, "live",
     '    if failed:\n        headline = f"{where} · {len(failed)} of {len(found)} refused"\n'
     '    elif job_result != "success":\n        headline = f"{where} · the job reported {job_result}"\n'
     '    elif silent:\n        headline = f"{where} · no results written"',
     '    if silent:\n        headline = f"{where} · no results written"\n'
     '    elif failed:\n        headline = f"{where} · {len(failed)} of {len(found)} refused"\n'
     '    elif job_result != "success":\n        headline = f"{where} · the job reported {job_result}"'),

    # Without the thread, the one case where the channel cannot infer the cause is the one carrying none.
    ("A run that wrote nothing loses its thread, so the post carries no cause", LIVE_POSTER, "live",
     "    detail = thread_body(failed) if failed else (\n"
     "        no_flows_cause(job_result, wrote_results) if silent else \"\")",
     '    detail = thread_body(failed) if failed else ""'),

    # Both artifact transfers are non-blocking, so an empty results directory is as likely to be a lost
    # upload as an excluded suite. Assuming results arrived reports the lost artifact as a deliberate
    # exclusion, which is the same mistake as the headline naming the artifact instead of the job.
    ("A lost artifact is reported as a deliberately excluded suite", LIVE_POSTER, "live",
     '    wrote_results = any(results.glob("**/TEST-*.xml"))', "    wrote_results = True"),

    # `Live flows` carries no `continue-on-error`, so a refused flow fails the job after writing its results,
    # and the upload that would have carried them is allowed to fail. Claiming the job stopped first is false
    # of exactly the case worth reading: a real refusal whose evidence was lost in transfer.
    ("A failed job is said to have stopped before any flow wrote results", LIVE_POSTER, "live",
     'f"The job ended `{mrkdwn(job_result)}` and no flow results reached the reporter. It may have "\n'
     '            "stopped before any flow ran, or written results that the upload or the download then '
     'lost. The "\n            "run log separates the two."',
     'f"The job ended `{mrkdwn(job_result)}` before any flow wrote results. The run log names which."'),

    ("A refused arm counts as a reset, so green goes silent with nothing watching", LIVE_POSTER, "live",
     "    if not red and reset_liveness_switch(token, channel, marker=marker, subject=subject):",
     "    if not red and (reset_liveness_switch(token, channel, marker=marker, subject=subject) or True):"),

    ("The alarm is pushed out even though the report never reached the channel", LIVE_POSTER, "live",
     "        return 0\n    if red and owns_liveness_switch():",
     "        pass\n    if red and owns_liveness_switch():"),

    ("Every live run resets the alarm, so a dead schedule is masked by a dispatch", LIVE_POSTER, "live",
     '    return os.environ.get("LIVENESS_OWNER", "").strip().lower() == "true"', "    return True"),

    ("The live alarm takes the nightly's marker, so each cancels the other's", LIVE_POSTER, "live",
     '    return f"live-liveness:{platform}:{environment}"', '    return f"nightly-liveness:{platform}"'),

    ("Both environments share one alarm, so sandbox going quiet is masked by qa", LIVE_POSTER, "live",
     '    return f"live-liveness:{platform}:{environment}"', '    return f"live-liveness:{platform}"'),

    # Distinct per environment and still containing the nightly's marker, so only the cross-reporter check
    # catches it. The sweep matches markers as substrings, so a live run would delete the nightly's alarm.
    ("The live marker contains the nightly's, so a live run deletes its alarm", LIVE_POSTER, "live",
     '    return f"live-liveness:{platform}:{environment}"',
     '    return f"nightly-liveness:{platform}:{environment}"'),

    ("The live workflow stops naming the alarm's owner, so no run ever arms it", LIVE_FLOWS, "workflows",
     "          LIVENESS_OWNER: ${{ github.event_name == 'schedule'",
     "          LIVENESS_OWNER_DISABLED: ${{ github.event_name == 'schedule'"),

    # Either condition rather than both. A dispatch on the default branch then owns the alarm and pushes it
    # out, so a schedule that has already stopped stays masked for as long as anyone keeps dispatching.
    ("Any default-branch run owns the live alarm, not only a scheduled one", LIVE_FLOWS, "workflows",
     "github.event_name == 'schedule' && github.ref_name",
     "github.event_name == 'schedule' || github.ref_name"),

    ("Any default-branch run owns the nightly alarm, not only a scheduled one", NIGHTLY_REPORT, "workflows",
     "== 'schedule'\n              && github.event.workflow_run.head_branch",
     "== 'schedule'\n              || github.event.workflow_run.head_branch"),

    # The operator carries the whole meaning, and inverting it reads as a typo rather than as a change of
    # policy: every run that is not the scheduled one would then own the alarm.
    ("The live alarm is owned by every run except the scheduled one", LIVE_FLOWS, "workflows",
     "github.event_name == 'schedule' && github.ref_name ==",
     "github.event_name != 'schedule' && github.ref_name !="),

    ("The nightly alarm is owned by every run except the scheduled one", NIGHTLY_REPORT, "workflows",
     "github.event.workflow_run.event == 'schedule'\n              && github.event.workflow_run.head_branch ==",
     "github.event.workflow_run.event != 'schedule'\n              && github.event.workflow_run.head_branch !="),

    ("The nightly report reads the reporting run's own identity, not the nightly's", NIGHTLY_REPORT, "workflows",
     "          NIGHTLY_RUN_ID: ${{ github.event.workflow_run.id }}\n", ""),

    ("The nightly report posts without its environment, so the token is a repository secret again", NIGHTLY_REPORT, "workflows",
     "    environment: ci-protected\n", ""),

    ("A green dispatch resets the live alarm, masking a schedule that has stopped", LIVE_POSTER, "live",
     "    if not red and not owns_liveness_switch():", "    if False:"),

    # The alarm that fires is the only thing a responder sees, and it fires a day after anyone could have
    # noticed. Naming the wrong suite in it sends them to a nightly that never stopped.
    ("The live alarm keeps the default subject, so it announces the nightly instead", LIVE_POSTER, "live",
     '    subject = f"live flows ({environment})"', '    subject = "nightly"'),

    # The filter decides whether any of the above ever runs on the file it is about. Dropping a workflow from
    # it leaves every assertion in place and none of them reachable by the change that breaks them.
    # Anchored through the trailing `push:` because the two blocks are identical, and a mutation that
    # matched both would be testing something else. That tail carries the mirror and ci.yml as well, so
    # each anchor below names every line between the one it breaks and `push:`. Adding an entry to the
    # filter therefore moves every anchor after it, and leaves them matching nothing.
    ("The harness stops running when the nightly changes", SCRIPTS, "workflows",
     "      - '.github/workflows/nightly.yml'\n      - '.github/workflows/card-reader-mirror.yml'\n"
     "      - '.github/workflows/ci.yml'\n      - '.github/workflows/qa-snapshot.yml'\n"
     "      - '.github/workflows/release.yml'\n      - '.github/workflows/public-surface.yml'\n  push:",
     "      - '.github/workflows/nightly-disabled.yml'\n"
     "      - '.github/workflows/card-reader-mirror.yml'\n      - '.github/workflows/ci.yml'\n"
     "      - '.github/workflows/qa-snapshot.yml'\n      - '.github/workflows/release.yml'\n"
     "      - '.github/workflows/public-surface.yml'\n  push:"),

    ("The harness stops running when a live workflow changes", SCRIPTS, "workflows",
     "      - '.github/workflows/live-*.yml'\n      - '.github/workflows/nightly.yml'\n"
     "      - '.github/workflows/card-reader-mirror.yml'\n      - '.github/workflows/ci.yml'\n"
     "      - '.github/workflows/qa-snapshot.yml'\n      - '.github/workflows/release.yml'\n"
     "      - '.github/workflows/public-surface.yml'\n  push:",
     "      - '.github/workflows/live-disabled-*.yml'\n      - '.github/workflows/nightly.yml'\n"
     "      - '.github/workflows/card-reader-mirror.yml'\n      - '.github/workflows/ci.yml'\n"
     "      - '.github/workflows/qa-snapshot.yml'\n      - '.github/workflows/release.yml'\n"
     "      - '.github/workflows/public-surface.yml'\n  push:"),

    ("The harness stops running when the card reader mirror changes", SCRIPTS, "workflows",
     "      - '.github/workflows/card-reader-mirror.yml'\n      - '.github/workflows/ci.yml'\n"
     "      - '.github/workflows/qa-snapshot.yml'\n      - '.github/workflows/release.yml'\n"
     "      - '.github/workflows/public-surface.yml'\n  push:",
     "      - '.github/workflows/card-reader-mirror-disabled.yml'\n"
     "      - '.github/workflows/ci.yml'\n      - '.github/workflows/qa-snapshot.yml'\n"
     "      - '.github/workflows/release.yml'\n      - '.github/workflows/public-surface.yml'\n  push:"),

    # The mirror's permission split. The token is what turns repository-controlled code into an identity
    # that can write the origin, and every one of these hands it to a run that publishes nothing.
    ("The mirror grants the OIDC token at the top, so both jobs inherit it", MIRROR, "workflows",
     "permissions:\n  contents: read\n\n# `bash` turns on pipefail, so a failure left of a `|` fails the step.\ndefaults:",
     "permissions:\n  contents: read\n  id-token: write\n\n# `bash` turns on pipefail, so a failure left of a `|` fails the step.\ndefaults:"),

    ("The fetch job is granted the token it has no use for", MIRROR, "workflows",
     "      id-token: none", "      id-token: write"),

    ("The publishing job's grant is dropped, so publishing cannot authenticate", MIRROR, "workflows",
     "      id-token: write", "      id-token: none"),

    # The jobs stop being alternatives, so a fetch-only dispatch publishes as well. It reads as a condition
    # somebody simplified.
    ("A fetch-only dispatch runs the publishing job too", MIRROR, "workflows",
     "    if: ${{ !inputs.fetch_only }}", "    if: ${{ always() }}"),

    ("The fetch job runs on every dispatch, including one that publishes", MIRROR, "workflows",
     "    if: ${{ inputs.fetch_only }}", "    if: ${{ always() }}"),

    # The role ARN in the job that cannot assume it. Harmless while the grant above stays `none`, which is
    # what makes it the half of the pair that arrives quietly: the ARN sits beside the code waiting for a
    # token grant to reach the same job.
    ("The fetch job is handed the publishing role's ARN", MIRROR, "workflows",
     "          VERSION: ${{ inputs.version }}\n          GPR_TOKEN: ${{ secrets.GPR_TOKEN }}",
     "          VERSION: ${{ inputs.version }}\n"
     "          ROLE_ARN: ${{ vars.AWS_MIRROR_PUBLISH_ROLE_ARN }}\n"
     "          GPR_TOKEN: ${{ secrets.GPR_TOKEN }}"),

    # A step deciding on the input, which reads as defence in depth while the job it sits in grants the
    # token either way.
    ("A step decides publishing on the input instead of the job", MIRROR, "workflows",
     "      - name: Authenticate to AWS\n        uses:",
     "      - name: Authenticate to AWS\n        if: ${{ !inputs.fetch_only }}\n        uses:"),

    # The dispatch input interpolated into the script body. `--version` is text somebody typed into a form,
    # and substitution happens before the shell runs, so a value that closes its own quote runs as a command
    # in the job holding the vendor token and the publishing credential.
    ("The version is interpolated into the publishing script", MIRROR, "workflows",
     '\n            python3 .github/scripts/mirror_card_reader.py --version "$VERSION"\n',
     '\n            python3 .github/scripts/mirror_card_reader.py --version "${{ inputs.version }}"\n'),

    # The push trigger. The environment admits protected branches only, so these widen what can start a
    # publish and leave the gate to a setting outside the repository.
    ("A push from any branch starts the mirror", MIRROR, "workflows",
     "    branches: [main, 'release/**']", "    branches: ['**']"),
    ("A push of any file starts the mirror", MIRROR, "workflows",
     "    paths:\n      - '.github/scripts/mirror_card_reader.py'\n  workflow_dispatch:",
     "  workflow_dispatch:"),
    ("A push mirrors nothing, since it names no version", MIRROR, "workflows",
     "            python3 .github/scripts/mirror_card_reader.py --all\n",
     "            true\n"),

    # The propose split: the vendor token in one job, the token that pushes a branch in the other.
    ("The propose fetch job is granted an OIDC token", PROPOSE, "workflows",
     "  fetch:\n    name: Fetch ${{ inputs.version }}\n    runs-on: ubuntu-latest\n"
     "    environment: card-reader-mirror\n    permissions:\n      contents: read\n      id-token: none",
     "  fetch:\n    name: Fetch ${{ inputs.version }}\n    runs-on: ubuntu-latest\n"
     "    environment: card-reader-mirror\n    permissions:\n      contents: read\n      id-token: write"),
    ("The propose fetch job is handed the App key", PROPOSE, "workflows",
     "          GPR_TOKEN: ${{ secrets.GPR_TOKEN }}\n",
     "          GPR_TOKEN: ${{ secrets.GPR_TOKEN }}\n          APP_KEY: ${{ secrets.CARD_READER_APP_KEY }}\n"),
    ("The propose pr job is handed the vendor token", PROPOSE, "workflows",
     "          GH_TOKEN: ${{ steps.app.outputs.token }}\n",
     "          GH_TOKEN: ${{ steps.app.outputs.token }}\n          GPR_TOKEN: ${{ secrets.GPR_TOKEN }}\n"),
    ("The propose pr job runs outside the reviewed environment", PROPOSE, "workflows",
     "    needs: fetch\n    runs-on: ubuntu-latest\n    environment: card-reader-mirror\n",
     "    needs: fetch\n    runs-on: ubuntu-latest\n"),
    ("The pull request is opened without waiting for the fetch", PROPOSE, "workflows",
     "    needs: fetch\n", ""),
    ("The version is interpolated into the propose script", PROPOSE, "workflows",
     '--version "$VERSION" --propose', '--version "${{ inputs.version }}" --propose'),

    # --propose's own refusals. Each mutation is a block written that should not have been.
    ("An insertion that pins nothing, or changes a pinned block, is written anyway", MIRROR_SCRIPT, "mirror",
     "    if pinned(edited) != {**pinned(source), version: list(coords)}:", "    if False:"),
    ("A block pinning a published path at a second digest is written anyway", MIRROR_SCRIPT, "mirror",
     "            if held.get(path := rel_path(group, artifact, ver, ext), sha) != sha]",
     "            if False]"),
    ("A version that is not digits and dots is written into the source", MIRROR_SCRIPT, "mirror",
     'VERSION = re.compile(r"[0-9]+(\\.[0-9]+)*")', 'VERSION = re.compile(r".*")'),
    ("A transitive declared through a property is accepted", MIRROR_SCRIPT, "mirror",
     "    if len(found) != 1 or not VERSION.fullmatch(found[0]):", "    if not found:"),
    ("A version already pinned is proposed again", MIRROR_SCRIPT, "mirror",
     "        if args.version in pinned(pathlib.Path(__file__).read_text()):", "        if False:"),

    # The runs themselves, driven end to end with the vendor and the bucket stubbed.
    ("--all mirrors only the first pinned version", MIRROR_SCRIPT, "mirror",
     "        versions = sorted(pinned(pathlib.Path(__file__).read_text())) if args.all else [args.version]",
     "        versions = sorted(pinned(pathlib.Path(__file__).read_text()))[:1] if args.all else [args.version]"),
    ("--all publishes each version as it is fetched, so a later failure leaves the earlier published",
     MIRROR_SCRIPT, "mirror",
     "            files = [file for version in versions for file in fetch(cfg, list(keys(version)), out)]\n",
     "            files = []\n"
     "            for version in versions:\n"
     "                files += fetch(cfg, list(keys(version)), out)\n"
     "                if publishing:\n"
     "                    publish(files, bucket, account)\n"),
    ("--propose writes the script before the transitive is fetched", MIRROR_SCRIPT, "mirror",
     '    reader = fetched("com/fiserv/ch", "ttp-payment", version, ("pom", "aar", "module"))\n',
     '    script.write_text(source + "\\n")\n'
     '    reader = fetched("com/fiserv/ch", "ttp-payment", version, ("pom", "aar", "module"))\n'),
    ("A registry path that resolves outside the tree is written anyway", MIRROR_SCRIPT, "mirror",
     "    if not path.is_relative_to(root):", "    if False:"),

    # The propose pull request step, run under bash against a stub gh.
    ("A rerun fails on the branch a failed run left behind", PROPOSE, "mirror",
     '            gh api -X PATCH "repos/$GITHUB_REPOSITORY/git/refs/heads/$branch" -f sha="$BASE_SHA" -F force=true >/dev/null\n',
     "            exit 1\n"),
    ("A branch under review in an open pull request is reset anyway", PROPOSE, "mirror",
     'Close that pull request to propose it again."\n              exit 1\n',
     'Close that pull request to propose it again."\n'),
    ("Any refusal to create the branch is taken for a stranded one", PROPOSE, "mirror",
     '            if [[ "$created" != *"Reference already exists"* ]]; then',
     "            if false; then"),

    # The live reporter's allowlist. Each of these widens what reaches a channel, and none of them looks
    # alarming in a diff, which is why they are covered rather than trusted.
    ("The failure message is reported whole, allowlist bypassed", LIVE_POSTER, "live",
     '    matched = REPORTABLE.findall(message)', '    matched = [message]'),

    ("The allowlist gains a catch-all, so any word is reportable", LIVE_POSTER, "live",
     r'    r"|(?i:\bno (?:compose hierarchies|detail reported)\b)",',
     '    r"|.+",'),

    ("The identifier pattern loses its case sensitivity, admitting the text beside it", LIVE_POSTER, "live",
     r'    r"|\b(?:code|serviceCode|declineCode|type)=[A-Za-z0-9_.-]{1,40}"',
     r'    r"|(?i:\b(?:code|serviceCode|declineCode|type)=.{1,40})"'),

    ("The status key takes any value again, not only digits", LIVE_POSTER, "live",
     r'    r"\bhttpStatus=\d{3}"',
     r'    r"\bhttpStatus=[A-Za-z0-9_.-]{1,40}"'),

    # A list that emptied is the case the notice is the whole message, and appending it to nothing left a
    # blank line where the failures had been.
    ("The notice is appended to the list rather than joined with it", LIVE_POSTER, "live",
     '        shown = lines + ([f"_{hidden} further failure(s) not listed here; see the run._"] if hidden '
     'else [])\n        body = "\\n".join(shown)',
     '        notice = f"\\n_{hidden} further failure(s) not listed here; see the run._" if hidden else ""\n'
     '        body = "\\n".join(lines) + notice'),

    ("The summary is no longer bounded", LIVE_POSTER, "live",
     '    return " ".join(dict.fromkeys(matched))[:300]', '    return " ".join(matched)'),

    # The thread post's bound. Cutting the finished string is what this replaced, and it is the version that
    # reads as a complete list while being anything but.
    ("The thread post is sliced mid-line again", LIVE_POSTER, "live",
     '    lines = [f"• `{mrkdwn(flow.suite)}` {mrkdwn(flow.name)} — {mrkdwn(flow.detail or \'\')}" '
     'for flow in failed]',
     '    return "\\n".join(f"• {flow.name} — {flow.detail}" for flow in failed)[:SLACK_TEXT_LIMIT]'),

    ("The dropped failures are no longer counted", LIVE_POSTER, "live",
     '        shown = lines + ([f"_{hidden} further failure(s) not listed here; see the run._"] if hidden '
     'else [])',
     '        shown = lines'),

    # W12, where the third-party emulator action is allowed to run. One row per route a secret takes into
    # that job, because the rule is about the job graph and each row is a different edge of it. The last
    # three spellings were each a review finding against the version of W12 that read expressions.
    ("The emulator step is handed a secret through its env", NIGHTLY, "workflows",
     "          emulator-options: -no-snapshot-save -no-window -gpu swiftshader_indirect"
     " -noaudio -no-boot-anim -camera-back none",
     "          emulator-options: -no-snapshot-save -no-window -gpu swiftshader_indirect"
     " -noaudio -no-boot-anim -camera-back none\n"
     "        env:\n          READER_PW: ${{ secrets.PAYABLI_MAVEN_PW_PROD }}"),

    ("The emulator action is handed a secret through its inputs", NIGHTLY, "workflows",
     '        # is waiting on rather than something this one can be talked into.\n        uses: reactivecircus/android-emulator-runner@PIN\n        with:\n',
     '        # is waiting on rather than something this one can be talked into.\n        uses: reactivecircus/android-emulator-runner@PIN\n        with:\n          repository-password: ${{ secrets.PAYABLI_MAVEN_PW_PROD }}\n'),

    # Job level, which every step inherits while none of them names it.
    ("The emulator job inherits a secret from its own env", NIGHTLY, "workflows",
     '      EMULATOR_ARCH: x86_64\n    steps:\n',
     "      EMULATOR_ARCH: x86_64\n      READER_PW: ${{ secrets.PAYABLI_MAVEN_PW_PROD }}\n    steps:\n"),

    ("The instrumented job is given the card reader credential", CI, "workflows",
     "      API_LEVEL: '34'\n      EMULATOR_TARGET: google_apis",
     "      PAYABLI_MAVEN_USER: ${{ secrets.PAYABLI_MAVEN_US_PROD }}\n"
     "      PAYABLI_MAVEN_PASSWORD: ${{ secrets.PAYABLI_MAVEN_PW_PROD }}\n"
     "      API_LEVEL: '34'\n      EMULATOR_TARGET: google_apis"),

    # Workflow level, inherited by every job and appearing in none of them.
    ("The workflow-level env hands every ci.yml job the card reader credential", CI, "workflows",
     "env:\n  # Never --info or --debug here: verbose Gradle logs can print repository credentials.\n"
     "  GRADLE_OPTS: -Dorg.gradle.console=plain",
     "env:\n  # Never --info or --debug here: verbose Gradle logs can print repository credentials.\n"
     "  GRADLE_OPTS: -Dorg.gradle.console=plain\n"
     "  READER_PW: ${{ secrets.PAYABLI_MAVEN_PW_PROD }}"),

    # An earlier step in the same job exports the value, so the emulator step inherits it without naming it.
    ("A step before the emulator exports a secret to the job's environment file", NIGHTLY, "workflows",
     '      - name: Enable KVM group perms\n',
     '      - name: Export\n        run: echo "READER_PW=${{ secrets.PAYABLI_MAVEN_PW_PROD }}" >> "$GITHUB_ENV"\n'
     + '      - name: Enable KVM group perms\n'),

    # GitHub's `format` escapes a brace by doubling it, so an expression reader that stops at the first
    # `}}` never reaches the secret.
    ("The emulator job's env hides a secret behind an escaped brace", NIGHTLY, "workflows",
     '      EMULATOR_ARCH: x86_64\n    steps:\n',
     "      EMULATOR_ARCH: x86_64\n"
     "      READER_PW: ${{ format('{{Hello {0}!}}', secrets.PAYABLI_MAVEN_PW_PROD) }}\n    steps:\n"),

    ("The emulator job exports the entire secrets context", NIGHTLY, "workflows",
     '      EMULATOR_ARCH: x86_64\n    steps:\n',
     "      EMULATOR_ARCH: x86_64\n      ALL_SECRETS: ${{ toJSON(secrets) }}\n    steps:\n"),

    # The edges between jobs. Outputs and artifacts carry values across without the word appearing.
    ("The emulator job waits on the job that holds the credential", NIGHTLY, "workflows",
     "    name: Unit + instrumented tests\n",
     "    name: Unit + instrumented tests\n    needs: card-present\n"),

    ("The emulator job downloads an artifact", NIGHTLY, "workflows",
     '      - name: Enable KVM group perms\n',
     "      - uses: actions/download-artifact@v8\n        with:\n          name: nightly-results-card-present\n"
     + '      - name: Enable KVM group perms\n'),

    # A job holding a secret, even on one step, lets every earlier action write what that step reads.
    ("An action in the nightly card-present job is left on a moving tag", NIGHTLY, "workflows",
     "      # step leaves behind.\n      - uses: actions/checkout@PIN\n",
     "      # step leaves behind.\n      - uses: actions/checkout@v7\n"),

    ("An action in the ci.yml card-present job is left on a moving tag", CI, "workflows",
     '      PAYABLI_MAVEN_PASSWORD: ${{ secrets.PAYABLI_MAVEN_PW_PROD }}\n    steps:\n      - uses: actions/checkout@PIN',
     '      PAYABLI_MAVEN_PASSWORD: ${{ secrets.PAYABLI_MAVEN_PW_PROD }}\n    steps:\n      - uses: actions/checkout@v7'),

    # W13. A results directory left out of the archive reaches `verdict` as a suite that wrote nothing.
    ("The results archive leaves out the unit test results", PACK, "workflows",
     "  \\( -path '*/build/test-results' -o -path '*/build/reports'",
     "  \\( -path '*/build/reports'"),

    # W9, and the reason it exists: W12 reads ci.yml, so the harness has to run when ci.yml changes.
    # Dropping it from the filter leaves every W12 assertion about that file unreachable by the change
    # that would break it, while the harness still reports a full pass on everything else.
    # :example runs in card-present and is counted there. Counting it as a unit module lets its results
    # stand in for a unit step that wrote none, which is the guard the two sets exist for.
    ("A silent card-present module is hidden by its sibling", COLLECTOR, "collector",
     'card_missing = card_step == "success" and (card_total == 0 or bool(card_silent))',
     'card_missing = card_step == "success" and card_total == 0'),

    ("A silent unit module is hidden by its sibling", COLLECTOR, "collector",
     'unit_missing = unit_step == "success" and (unit_total == 0 or bool(unit_silent))',
     'unit_missing = unit_step == "success" and unit_total == 0'),

    ("A card-present module is counted under the unit job", COLLECTOR, "workflows",
     'for module in ("taptopay", "example")',
     'for module in ("taptopay",)'),

    ("The harness stops running when only ci.yml changes", SCRIPTS, "workflows",
     "      - '.github/workflows/card-reader-mirror.yml'\n      - '.github/workflows/ci.yml'\n"
     "      - '.github/workflows/qa-snapshot.yml'\n      - '.github/workflows/release.yml'\n"
     "      - '.github/workflows/public-surface.yml'\n  push:",
     "      - '.github/workflows/card-reader-mirror.yml'\n  push:"),

    ("The harness stops running when release.yml changes", SCRIPTS, "workflows",
     "      - '.github/workflows/qa-snapshot.yml'\n      - '.github/workflows/release.yml'\n"
     "      - '.github/workflows/public-surface.yml'\n  push:",
     "      - '.github/workflows/qa-snapshot.yml'\n  push:"),

    # The gate's own workflow, on each trigger: a pull request that touches nothing else would
    # rewrite the gate with no check reading it.
    ("The harness stops running when the gate's workflow changes on a pull request", SCRIPTS,
     "workflows",
     "      - '.github/workflows/qa-snapshot.yml'\n      - '.github/workflows/release.yml'\n"
     "      - '.github/workflows/public-surface.yml'\n  push:",
     "      - '.github/workflows/qa-snapshot.yml'\n      - '.github/workflows/release.yml'\n"
     "      - '.github/workflows/public-surface-disabled.yml'\n  push:"),

    ("The harness stops running when the gate's workflow changes on a push", SCRIPTS, "workflows",
     "      - '.github/workflows/qa-snapshot.yml'\n      - '.github/workflows/release.yml'\n"
     "      - '.github/workflows/public-surface.yml'\n\nconcurrency:",
     "      - '.github/workflows/qa-snapshot.yml'\n      - '.github/workflows/release.yml'\n"
     "      - '.github/workflows/public-surface-disabled.yml'\n\nconcurrency:"),

    ("Release drops a suite ci.yml runs", RELEASE, "workflows",
     ":testutils:test :taptopay:test :example:test\n          ./gradlew -p build-logic test",
     ":testutils:test :taptopay:test\n          ./gradlew -p build-logic test"),

    # The release. Each row is green on every check but its own, and each is a publish that cannot be undone.
    ('Release overrides the version it read with command export', RELEASE, "workflows",
     "          version=$(sed -n 's/^payabli.version=//p' gradle.properties)\n          release=",
     "          version=$(sed -n 's/^payabli.version=//p' gradle.properties)\n          command export version=0.0.1\n          release="),

    ('Release overrides the version it read with builtin export', RELEASE, "workflows",
     "          version=$(sed -n 's/^payabli.version=//p' gradle.properties)\n          release=",
     "          version=$(sed -n 's/^payabli.version=//p' gradle.properties)\n          builtin export version=0.0.1\n          release="),

    ('Release overrides the version it read with a function', RELEASE, "workflows",
     "          version=$(sed -n 's/^payabli.version=//p' gradle.properties)\n          release=",
     "          version=$(sed -n 's/^payabli.version=//p' gradle.properties)\n          set_version() { version=0.0.1; }; set_version\n          release="),

    ('Release overrides the version it read with declare', RELEASE, "workflows",
     "          version=$(sed -n 's/^payabli.version=//p' gradle.properties)\n          release=",
     "          version=$(sed -n 's/^payabli.version=//p' gradle.properties)\n          declare version=0.0.1\n          release="),

    ('Release overrides the CI count it read with command export', RELEASE, "workflows",
     '          if [ "$passed" -lt 1 ]; then\n            echo "::error::the latest CI run on $BRANCH for $SHA did not pass. Dispatch',
     '          command export passed=1\n          if [ "$passed" -lt 1 ]; then\n            echo "::error::the latest CI run on $BRANCH for $SHA did not pass. Dispatch'),

    ("Release skips the check job's CI gate with a step condition", RELEASE, "workflows",
     '      - name: Check CI passed on the branch for this commit\n        env:\n          GH_TOKEN: ${{ github.token }}\n          SHA: ${{ inputs.commit }}\n',
     '      - name: Check CI passed on the branch for this commit\n        if: false\n        env:\n          GH_TOKEN: ${{ github.token }}\n          SHA: ${{ inputs.commit }}\n'),

    ('Release lets the on-branch guard fail without failing the job', RELEASE, "workflows",
     '      - name: Check the commit is on its release or hotfix branch\n',
     '      - name: Check the commit is on its release or hotfix branch\n        continue-on-error: true\n'),

    ("Release runs the check's CI gate under another shell", RELEASE, "workflows",
     "      - name: Check CI passed on the branch for this commit\n        env:\n",
     "      - name: Check CI passed on the branch for this commit\n        shell: sh {0}\n        env:\n"),

    ("Release runs the release job's steps under sh, without pipefail", RELEASE, "workflows",
     "    needs: [check, test, build]\n", "    needs: [check, test, build]\n    defaults:\n      run:\n        shell: sh\n"),

    ("Release uploads from a self-hosted runner", RELEASE, "workflows",
     "    runs-on: ubuntu-latest\n    environment: release\n", "    runs-on: self-hosted\n    environment: release\n"),

    ("Release writes the notes even when the upload failed", RELEASE, "workflows",
     "      - name: Create the GitHub Release\n", "      - name: Create the GitHub Release\n        if: always()\n"),

    ('Release lets the check job write the repository', RELEASE, "workflows",
     '    permissions:\n      contents: read\n      # To read the CI runs for this commit.\n      actions: read\n    outputs:',
     '    permissions:\n      contents: write\n      # To read the CI runs for this commit.\n      actions: read\n    outputs:'),

    ("Release rewrites a later step's environment through GITHUB_ENV", RELEASE, "workflows",
     '          if [ -z "$branch" ]; then\n',
     '          echo "SHA=$GITHUB_SHA" >> "$GITHUB_ENV"\n          if [ -z "$branch" ]; then\n'),

    ("Release hands every secret to the whole build job through a job-level env", RELEASE, "workflows",
     "    name: Build the release\n    needs: [check]\n",
     "    name: Build the release\n    needs: [check]\n    env:\n      ALL_SECRETS: ${{ toJSON(secrets) }}\n"),

    ('Release hands every secret to every job through a workflow-level env', RELEASE, "workflows",
     'permissions:\n  contents: read\n\n#',
     'env:\n  ALL_SECRETS: ${{ toJSON(secrets) }}\npermissions:\n  contents: read\n\n#'),

    ("Release hands the release job a secret through its job-level env", RELEASE, "workflows",
     "    name: Tag, upload and write the release\n",
     "    name: Tag, upload and write the release\n    env:\n      KEY: ${{ secrets.PAYABLI_MAVEN_PW_PROD }}\n"),

    ('Release overrides the version it read with export', RELEASE, "workflows",
     "          version=$(sed -n 's/^payabli.version=//p' gradle.properties)\n          release=",
     "          version=$(sed -n 's/^payabli.version=//p' gradle.properties)\n          export version=0.0.1\n          release="),

    ('Release overrides the version it read with printf -v', RELEASE, "workflows",
     "          version=$(sed -n 's/^payabli.version=//p' gradle.properties)\n          release=",
     "          version=$(sed -n 's/^payabli.version=//p' gradle.properties)\n          printf -v version 0.0.1\n          release="),

    ('Release overrides the version it read with eval', RELEASE, "workflows",
     "          version=$(sed -n 's/^payabli.version=//p' gradle.properties)\n          release=",
     "          version=$(sed -n 's/^payabli.version=//p' gradle.properties)\n          eval version=0.0.1\n          release="),

    ('Release tags again on a resumed run, the guard removed', RELEASE, "workflows",
     '          if [ -z "$tagged" ]; then\n',
     '          if true; then\n'),

    ('Release tags only when the version is already tagged', RELEASE, "workflows",
     'if [ -z "$tagged" ]; then',
     'if [ -n "$tagged" ]; then'),

    ('Release takes a CI run from any branch, the branch filter echoed beside the query', RELEASE, "workflows",
     '--event push \\\n            --branch "$BRANCH" --limit 1 --json conclusion --jq \'[.[] | select(.conclusion == "success")] | length\')\n          if [ "$passed" -lt 1 ]; then\n            echo "::error::the latest CI run on $BRANCH for $SHA did not pass. Dispatch',
     '--event push \\\n            --json conclusion --jq \'[.[] | select(.conclusion == "success")] | length\')\n          echo \'--branch "$BRANCH"\'\n          if [ "$passed" -lt 1 ]; then\n            echo "::error::the latest CI run on $BRANCH for $SHA did not pass. Dispatch'),

    ('Release hard-codes the version it tags, the property name echoed beside it', RELEASE, "workflows",
     "          version=$(sed -n 's/^payabli.version=//p' gradle.properties)\n          release=",
     '          echo payabli.version=; version=0.0.1\n          release='),

    ("Release fetches GitHub's host keys without a token", RELEASE, "workflows",
     '          RELEASE_DEPLOY_KEY: ${{ secrets.RELEASE_DEPLOY_KEY }}\n          GH_TOKEN: ${{ github.token }}\n        run: |\n          tagged=',
     '          RELEASE_DEPLOY_KEY: ${{ secrets.RELEASE_DEPLOY_KEY }}\n        run: |\n          tagged='),

    ('Release hands the whole secrets context to a Gradle step', RELEASE, "workflows",
     '          PAYABLI_MAVEN_PASSWORD: ${{ secrets.PAYABLI_MAVEN_PW_PROD }}\n        run: |\n          ./gradlew :core:test',
     '          PAYABLI_MAVEN_PASSWORD: ${{ secrets.PAYABLI_MAVEN_PW_PROD }}\n          ALL_SECRETS: ${{ toJSON(secrets) }}\n        run: |\n          ./gradlew :core:test'),

    ('Release echoes the SSH options and pushes the tag without them', RELEASE, "workflows",
     '            GIT_SSH_COMMAND="ssh -i $key -o IdentitiesOnly=yes -o StrictHostKeyChecking=yes -o UserKnownHostsFile=$hosts" \\\n              git push',
     '            echo "ssh -i $key -o IdentitiesOnly=yes -o StrictHostKeyChecking=yes -o UserKnownHostsFile=$hosts"\n            git push'),

    ('Release echoes the CI guard instead of running it', RELEASE, "workflows",
     '          if [ "$passed" -lt 1 ]; then\n            echo "::error::the latest CI run on $BRANCH for $SHA did not pass. Dispatch once CI on $BRANCH has passed."\n            exit 1\n          fi\n',
     "          echo 'if [ $passed -lt 1 ] ; then exit 1 ; fi'\n"),

    ("Release publishes main's head as the approved commit", RELEASE, "workflows",
     '      commit: ${{ inputs.commit }}\n    steps:\n',
     '      commit: ${{ github.sha }}\n    steps:\n'),

    ('Release publishes a literal version rather than the one read', RELEASE, "workflows",
     '      version: ${{ steps.version.outputs.version }}\n      commit:',
     '      version: 0.0.1\n      commit:'),

    ('Release lets a commit with no successful CI through the check', RELEASE, "workflows",
     '[ "$passed" -lt 1 ]; then\n            echo "::error::the latest CI run on $BRANCH for $SHA did not pass. Dispatch',
     '[ "$passed" -lt 0 ]; then\n            echo "::error::the latest CI run on $BRANCH for $SHA did not pass. Dispatch'),

    ('Release refuses a full SHA and accepts anything else', RELEASE, "workflows",
     'if [[ ! "$COMMIT" =~',
     'if [[ "$COMMIT" =~'),

    ('Release refuses a commit on its branch and accepts one off it', RELEASE, "workflows",
     '[ "$(git merge-base "$COMMIT" "$tip")" = "$COMMIT" ]; then',
     '[ "$(git merge-base "$COMMIT" "$tip")" != "$COMMIT" ]; then'),

    ('Release refuses a release version and accepts a candidate', RELEASE, "workflows",
     'if [[ ! "$version" =~ $release ]]',
     'if [[ "$version" =~ $release ]]'),

    ('Release reads any version as a release version', RELEASE, "workflows",
     'release=\'^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$\'\n          if [[ ! "$version"',
     'release=\'^.*$\'\n          if [[ ! "$version"'),

    ("Release builds before the commit is checked", RELEASE, "workflows",
     "    name: Build the release\n    needs: [check]\n", "    name: Build the release\n"),

    ("Release tags and uploads without waiting for the build", RELEASE, "workflows",
     "    needs: [check, test, build]\n", "    needs: [check, test]\n"),

    ("Release tags and uploads without waiting for the suites", RELEASE, "workflows",
     "    needs: [check, test, build]\n", "    needs: [check, build]\n"),

    ('Release pushes the tag without the deploy key', RELEASE, "workflows",
     'GIT_SSH_COMMAND="ssh -i $key -o IdentitiesOnly=yes',
     'GIT_SSH_COMMAND="ssh -o IdentitiesOnly=yes'),

    ('Release lets the push fall back to another SSH identity', RELEASE, "workflows",
     '-i $key -o IdentitiesOnly=yes',
     '-i $key'),

    ('Release pushes the tag over HTTPS, where the deploy key is not used', RELEASE, "workflows",
     'git push "git@github.com:$GITHUB_REPOSITORY.git"',
     'git push "https://github.com/$GITHUB_REPOSITORY.git"'),

    ('Release tags a version other than the one the check read', RELEASE, "workflows",
     '          VERSION: ${{ needs.check.outputs.version }}\n          COMMIT: ${{ needs.check.outputs.commit }}\n          RELEASE_DEPLOY_KEY',
     '          VERSION: 0.0.1\n          COMMIT: ${{ needs.check.outputs.commit }}\n          RELEASE_DEPLOY_KEY'),

    ("Release tags main's head through the tag step's own env", RELEASE, "workflows",
     '          VERSION: ${{ needs.check.outputs.version }}\n          COMMIT: ${{ needs.check.outputs.commit }}\n          RELEASE_DEPLOY_KEY',
     '          VERSION: ${{ needs.check.outputs.version }}\n          COMMIT: ${{ github.sha }}\n          RELEASE_DEPLOY_KEY'),

    ("Release checks main's head is named in full rather than the named commit", RELEASE, "workflows",
     '      - name: Check the commit is named in full\n        env:\n          COMMIT: ${{ inputs.commit }}\n',
     '      - name: Check the commit is named in full\n        env:\n          COMMIT: ${{ github.sha }}\n'),

    ("Release checks main's head is on the branch rather than the named commit", RELEASE, "workflows",
     '        id: branch\n        env:\n          COMMIT: ${{ inputs.commit }}\n',
     '        id: branch\n        env:\n          COMMIT: ${{ github.sha }}\n'),

    ("Release takes main's head when no commit is named", RELEASE, "workflows",
     '        description: "Full 40-character SHA of the commit to release, on release/<version> or hotfix/<version>"\n        required: true\n',
     '        description: "Full 40-character SHA of the commit to release, on release/<version> or hotfix/<version>"\n        required: false\n'),

    ("Release can be dispatched with no notes", RELEASE, "workflows",
     '        description: "Release notes (markdown), published as the release body"\n        required: true\n',
     '        description: "Release notes (markdown), published as the release body"\n        required: false\n'),

    ("Release notes are dispatched as a switch rather than text", RELEASE, "workflows",
     '        required: true\n        type: string\n\n',
     '        required: true\n        type: boolean\n\n'),

    ("Release tags a run whose notes are blank", RELEASE, "workflows",
     '          if [ -z "${RELEASE_NOTES//[[:space:]]/}" ]; then\n',
     '          if [ -n "${RELEASE_NOTES//[[:space:]]/}" ]; then\n'),

    ("Release publishes notes the dispatch did not carry", RELEASE, "workflows",
     '          # Through the environment, so the text is never parsed as shell.\n          RELEASE_NOTES: ${{ inputs.release_notes }}\n',
     '          # Through the environment, so the text is never parsed as shell.\n          RELEASE_NOTES: ${{ github.event.head_commit.message }}\n'),

    ("Release generates its notes from pull request titles", RELEASE, "workflows",
     '--notes-file "$RUNNER_TEMP/release-notes.md"\n', '--generate-notes\n'),

    ('Release accepts a short SHA, which can resolve to another commit', RELEASE, "workflows",
     '^[0-9a-f]{40}$',
     '^[0-9a-f]+$'),

    ('Release tags a commit that is not on its branch', RELEASE, "workflows",
     'git merge-base "$COMMIT" "$tip"',
     'git merge-base "$COMMIT" HEAD'),

    ("Release checks CI for main's head rather than the named commit", RELEASE, "workflows",
     '          SHA: ${{ inputs.commit }}\n',
     '          SHA: ${{ github.sha }}\n'),

    ("Release reads the version at main's head", RELEASE, "workflows",
     '          ref: ${{ inputs.commit }}\n          fetch-depth: 0\n',
     '          fetch-depth: 0\n'),

    ("Release tags main's head rather than the approved commit", RELEASE, "workflows",
     'actions/runs/$GITHUB_RUN_ID" "$COMMIT"',
     'actions/runs/$GITHUB_RUN_ID" "$GITHUB_SHA"'),

    ("Release writes the dispatcher's handle into the permanent tag", RELEASE, "workflows",
     '-m "Payabli Android SDK $VERSION" \\\n', '-m "Payabli Android SDK $VERSION, dispatched by $GITHUB_TRIGGERING_ACTOR" \\\n'),

    ("Release's tag no longer links the run that made it", RELEASE, "workflows",
     '-m "Released by $GITHUB_SERVER_URL/$GITHUB_REPOSITORY/actions/runs/$GITHUB_RUN_ID"', '-m "Released"'),

    ('Release starts on a tag push, so a person creates the release', RELEASE, "workflows",
     'on:\n  workflow_dispatch:\n',
     "on:\n  workflow_dispatch:\n  push:\n    tags: ['*']\n"),

    ('Release tags a commit whatever CI said about it', RELEASE, "workflows",
     '--jq \'[.[] | select(.conclusion == "success")] | length\')\n          if [ "$passed" -lt 1 ]; then\n            echo "::error::the latest CI run on $BRANCH for $SHA did not pass. Dispatch',
     '--jq \'length\')\n          if [ "$passed" -lt 1 ]; then\n            echo "::error::the latest CI run on $BRANCH for $SHA did not pass. Dispatch'),

    ('Release tags a commit whose CI ran on any branch', RELEASE, "workflows",
     ' \\\n            --branch "$BRANCH" --limit 1 --json conclusion --jq \'[.[] | select(.conclusion == "success")] | length\')\n          if [ "$passed" -lt 1 ]; then\n            echo "::error::the latest CI run on $BRANCH for $SHA did not pass. Dispatch',
     ' \\\n            --json conclusion --jq \'[.[] | select(.conclusion == "success")] | length\')\n          if [ "$passed" -lt 1 ]; then\n            echo "::error::the latest CI run on $BRANCH for $SHA did not pass. Dispatch'),

    ('Release tags from any branch', RELEASE, "workflows",
     'if [ "$GITHUB_REF" != "refs/heads/main" ]; then',
     'if [ "$GITHUB_REF" = "" ]; then'),

    ('Release skips a dispatch off main in silence instead of failing it', RELEASE, "workflows",
     "    name: Check the commit can be released\n",
     "    name: Check the commit can be released\n    if: github.ref == 'refs/heads/main'\n"),

    ("Release builds only on a tag ref, which a dispatch from main never is", RELEASE, "workflows",
     "    name: Build the release\n    needs: [check]\n",
     "    name: Build the release\n    needs: [check]\n    if: startsWith(github.ref, 'refs/tags/')\n"),

    ('Release hands the deploy key to the build', RELEASE, "workflows",
     '          PAYABLI_MAVEN_PASSWORD: ${{ secrets.PAYABLI_MAVEN_PW_PROD }}\n        run: ./gradlew publish\n',
     '          PAYABLI_MAVEN_PASSWORD: ${{ secrets.PAYABLI_MAVEN_PW_PROD }}\n          KEY: ${{ secrets.RELEASE_DEPLOY_KEY }}\n        run: ./gradlew publish\n'),

    ("Release trusts GitHub's host key on first use", RELEASE, "workflows",
     '-o StrictHostKeyChecking=yes',
     '-o StrictHostKeyChecking=no'),

    ('Release pushes over a version already tagged on another commit', RELEASE, "workflows",
     '          GH_TOKEN: ${{ github.token }}\n'
     '        run: |\n'
     '          tagged=\n'
     '          if [ -n "$(git tag --list "$VERSION")" ]; then\n'
     '            tagged=$(git rev-parse "refs/tags/$VERSION^{commit}")\n'
     '          fi\n'
     '          if [ -n "$tagged" ] && [ "$tagged" != "$COMMIT" ]; then\n'
     '            echo "::error::tag $VERSION already names $tagged, not $COMMIT. Take the next version."\n'
     '            exit 1\n',
     '          GH_TOKEN: ${{ github.token }}\n'
     '        run: |\n'
     '          tagged=\n'
     '          if [ -n "$(git tag --list "$VERSION")" ]; then\n'
     '            tagged=$(git rev-parse "refs/tags/$VERSION^{commit}")\n'
     '          fi\n'
     '          if [ -n "$tagged" ] && [ "$tagged" = "$COMMIT" ]; then\n'
     '            echo "::error::tag $VERSION already names $tagged, not $COMMIT. Take the next version."\n'
     '            exit 1\n'),

    # The release is one run. A dispatch from inside it is a second run nobody approved.
    ("Release starts another run", RELEASE, "workflows",
     "      - uses: actions/download-artifact",
     "      - name: Start another run\n        env:\n          GH_TOKEN: ${{ github.token }}\n"
     "        run: gh workflow run release.yml --repo \"$GITHUB_REPOSITORY\"\n\n"
     "      - uses: actions/download-artifact"),

    ("Release tags and uploads through a failed check, a red suite or a failed build", RELEASE, "workflows",
     "    needs: [check, test, build]\n", "    needs: [check, test, build]\n    if: always()\n"),

    ('Release publishes a version other than the committed one', RELEASE, "workflows",
     '        run: ./gradlew publish\n',
     '        run: ./gradlew publish -Ppayabli.version=0.1.0\n'),

    ('Release uploads with nobody approving it', RELEASE, "workflows",
     '    environment: release\n',
     ''),

    ("Release builds in the release environment too, beside Gradle", RELEASE, "workflows",
     "    name: Build the release\n    needs: [check]\n    runs-on: ubuntu-latest\n"
     "    # The Maven credential is an environment secret, released only to a run on main, release/* or hotfix/*. A\n"
     "    # dispatch from any other branch is refused at the environment.\n"
     "    environment: ci-protected\n",
     "    name: Build the release\n    needs: [check]\n    runs-on: ubuntu-latest\n"
     "    environment: release\n"),

    ('Release grants the publishing token to every job', RELEASE, "workflows",
     'permissions:\n  contents: read\n\n#',
     'permissions:\n  contents: read\n  id-token: write\n\n#'),

    ("Release runs Gradle beside the deploy key and the publishing token", RELEASE, "workflows",
     "      # For the uploader, and the tags and main the steps below read. Named by SHA: a branch ref makes the\n",
     "      - run: ./gradlew help\n      # For the uploader, and the tags and main the steps below read. Named by SHA: a branch ref makes the\n"),

    ("Release hands the upload step a secret", RELEASE, "workflows",
     "          VERSION: ${{ needs.check.outputs.version }}\n          ROLE_ARN",
     "          VERSION: ${{ needs.check.outputs.version }}\n          TOKEN: ${{ secrets.PAYABLI_MAVEN_PW_PROD }}\n          ROLE_ARN"),

    ("Release uploads a version the check never read", RELEASE, "workflows",
     "          VERSION: ${{ needs.check.outputs.version }}\n          ROLE_ARN",
     "          VERSION: 0.0.1\n          ROLE_ARN"),

    ('Release uploads to the QA prefix', RELEASE, "workflows",
     '--prefix maven --version',
     '--prefix maven-qa --version'),

    ("Release subject check expects a branch, which the release role never grants", RELEASE, "workflows",
     "EXPECTED: repo:payabli@139794672/sdk-android@1311286517:environment:release",
     "EXPECTED: repo:payabli@139794672/sdk-android@1311286517:ref:refs/heads/main"),

    ("Release subject check compares by prefix", RELEASE, "workflows",
     'if [ "$sub" != "$EXPECTED" ]; then', 'if [[ "$sub" != "$EXPECTED"* ]]; then'),

    ('Release lets a queued upload cancel one mid-upload', RELEASE, "workflows",
     '      group: maven-release\n      cancel-in-progress: false\n',
     '      group: maven-release\n      cancel-in-progress: true\n'),

    ('Release runs an action on a moving tag', RELEASE, "workflows",
     'actions/download-artifact@PIN',
     'actions/download-artifact@v8'),

    ("Release attaches the staging tree to the GitHub Release", RELEASE, "workflows",
     '--notes-file "$RUNNER_TEMP/release-notes.md"\n',
     '--notes-file "$RUNNER_TEMP/release-notes.md" build/staging-repo/com/payabli/*/*/*.aar\n'),

    # Without it `gh` creates the tag itself, from main's head, when the push above did not land.
    ("Release lets gh create a missing tag", RELEASE, "workflows",
     "--verify-tag ", ""),

    ("Release writes the notes at the run's ref rather than the version the check read", RELEASE, "workflows",
     "          TAG: ${{ needs.check.outputs.version }}\n", "          TAG: ${{ github.ref_name }}\n"),

    ("Release upload is block-buffered, so a cancelled one logs nothing", RELEASE, "workflows",
     '          PYTHONUNBUFFERED: "1"\n', ""),

    ("Release runs the uploader at the commit being released rather than its own", RELEASE, "workflows",
     "          fetch-depth: 0\n          persist-credentials: false\n",
     "          ref: ${{ needs.check.outputs.commit }}\n          fetch-depth: 0\n          persist-credentials: false\n"),

    ("Release builds main's head rather than the commit the check passed", RELEASE, "workflows",
     "    name: Build the release\n    needs: [check]\n    runs-on: ubuntu-latest\n    # The Maven credential is an environment secret, released only to a run on main, release/* or hotfix/*. A\n    # dispatch from any other branch is refused at the environment.\n    environment: ci-protected\n    permissions:\n      contents: read\n    steps:\n      - uses: actions/checkout@PIN\n"
     "        with:\n          ref: ${{ needs.check.outputs.commit }}\n",
     "    name: Build the release\n    needs: [check]\n    runs-on: ubuntu-latest\n    # The Maven credential is an environment secret, released only to a run on main, release/* or hotfix/*. A\n    # dispatch from any other branch is refused at the environment.\n    environment: ci-protected\n    permissions:\n      contents: read\n    steps:\n      - uses: actions/checkout@PIN\n"),

    ("Release tests main's head rather than the commit the check passed", RELEASE, "workflows",
     "    name: Test the release\n    needs: [check]\n    runs-on: ubuntu-latest\n    # The Maven credential is an environment secret, released only to a run on main, release/* or hotfix/*. A\n    # dispatch from any other branch is refused at the environment.\n    environment: ci-protected\n    permissions:\n      contents: read\n    steps:\n      - uses: actions/checkout@PIN\n"
     "        with:\n          ref: ${{ needs.check.outputs.commit }}\n",
     "    name: Test the release\n    needs: [check]\n    runs-on: ubuntu-latest\n    # The Maven credential is an environment secret, released only to a run on main, release/* or hotfix/*. A\n    # dispatch from any other branch is refused at the environment.\n    environment: ci-protected\n    permissions:\n      contents: read\n    steps:\n      - uses: actions/checkout@PIN\n"),

    ("Release tests before the commit is checked", RELEASE, "workflows",
     "    name: Test the release\n    needs: [check]\n", "    name: Test the release\n"),

    # A re-run of a half-finished upload completes from this tree, and a rebuild's bytes are refused.
    ("Release keeps no tree to complete a half-finished upload from", RELEASE, "workflows",
     RELEASE_KEEP_TREE, ""),

    ("Release uploads a tree other than the one the build kept", RELEASE, "workflows",
     "      - uses: actions/download-artifact@PIN\n        with:\n"
     "          name: staging-repo\n",
     "      - uses: actions/download-artifact@PIN\n        with:\n"
     "          name: staging-repo-rebuilt\n"),

    # Three reorderings, each of which leaves every step intact and correct. The subject check after the
    # tag spends the number before a moved setting is found; the upload before the tag writes keys under
    # a version another commit may yet take; the notes before the upload announce what is not there.
    ("Release checks the subject only after it has tagged", RELEASE, "workflows",
     RELEASE_SUBJECT_THEN_TAG, RELEASE_TAG_THEN_SUBJECT),

    ("Release uploads before it tags", RELEASE, "workflows",
     RELEASE_TAG_THEN_UPLOAD, RELEASE_UPLOAD_THEN_TAG),

    ("Release writes the notes before it uploads", RELEASE, "workflows",
     RELEASE_UPLOAD_THEN_NOTES, RELEASE_NOTES_THEN_UPLOAD),


    # What the tag guard compares. Each keeps every word of the guard and refuses nothing.
    ('Release compares the named commit with itself rather than with the tag', RELEASE, "workflows",
     '          GH_TOKEN: ${{ github.token }}\n'
     '        run: |\n'
     '          tagged=\n'
     '          if [ -n "$(git tag --list "$VERSION")" ]; then\n'
     '            tagged=$(git rev-parse "refs/tags/$VERSION^{commit}")\n'
     '          fi\n'
     '          if [ -n "$tagged" ] && [ "$tagged" != "$COMMIT" ]; then\n'
     '            echo "::error::tag $VERSION already names $tagged, not $COMMIT. Take the next version."\n'
     '            exit 1\n',
     '          GH_TOKEN: ${{ github.token }}\n'
     '        run: |\n'
     '          tagged=\n'
     '          if [ -n "$(git tag --list "$VERSION")" ]; then\n'
     '            tagged=$COMMIT\n'
     '          fi\n'
     '          if [ -n "$tagged" ] && [ "$tagged" != "$COMMIT" ]; then\n'
     '            echo "::error::tag $VERSION already names $tagged, not $COMMIT. Take the next version."\n'
     '            exit 1\n'),

    ('Release looks the tag up under another name, so a resume pushes it again', RELEASE, "workflows",
     '          GH_TOKEN: ${{ github.token }}\n'
     '        run: |\n'
     '          tagged=\n'
     '          if [ -n "$(git tag --list "$VERSION")" ]; then\n'
     '            tagged=$(git rev-parse "refs/tags/$VERSION^{commit}")\n'
     '          fi\n'
     '          if [ -n "$tagged" ] && [ "$tagged" != "$COMMIT" ]; then\n'
     '            echo "::error::tag $VERSION already names $tagged, not $COMMIT. Take the next version."\n'
     '            exit 1\n',
     '          GH_TOKEN: ${{ github.token }}\n'
     '        run: |\n'
     '          tagged=\n'
     '          if [ -n "$(git tag --list "v$VERSION")" ]; then\n'
     '            tagged=$(git rev-parse "refs/tags/$VERSION^{commit}")\n'
     '          fi\n'
     '          if [ -n "$tagged" ] && [ "$tagged" != "$COMMIT" ]; then\n'
     '            echo "::error::tag $VERSION already names $tagged, not $COMMIT. Take the next version."\n'
     '            exit 1\n'),

    # Any other depth fetches no tags, so the lookup finds none and a spent number is a refused push.
    ("Release checks out without the tags", RELEASE, "workflows",
     "          fetch-depth: 0\n          persist-credentials: false\n", "          persist-credentials: false\n"),

    ("Release leaves the checkout's credential on the runner beside the deploy key", RELEASE, "workflows",
     "          fetch-depth: 0\n          persist-credentials: false\n", "          fetch-depth: 0\n"),

    # Every version after the first reports "already exists" and finishes green with no release written.
    ("Release skips the notes when any release exists", RELEASE, "workflows",
     'select(.tagName == \\"$TAG\\")', 'select(.tagName != \\"\\")'),

    ("QA snapshot stamps a literal base, naming no version it precedes", QA, "workflows",
     "base=$(grep '^payabli.version=' gradle.properties | cut -d= -f2)", "base=0.0.9"),
    ("QA check skips the head check with a step condition", QA, "workflows",
     "      - name: Check the commit is the head of the branch dispatched\n",
     "      - name: Check the commit is the head of the branch dispatched\n        if: false\n"),

    ("QA check lets the full-SHA check fail without failing the job", QA, "workflows",
     "      - name: Check the commit is named in full\n",
     "      - name: Check the commit is named in full\n        continue-on-error: true\n"),

    ("QA publish skips the subject check with a step condition", QA, "workflows",
     "      - name: Check the OIDC subject the trust policies expect\n",
     "      - name: Check the OIDC subject the trust policies expect\n        if: false\n"),

    # A missing environment is created with no reviewer, and the role trusts its subject.
    ("QA check publishes into an environment nobody reviews", QA, "workflows",
     '          if [ "$reviewers" -lt 1 ]; then\n',
     '          if [ "$reviewers" -lt 0 ]; then\n'),

    ("QA check counts every protection rule as a reviewer", QA, "workflows",
     '[.protection_rules[] | select(.type == "required_reviewers")] | length',
     "[.protection_rules[]] | length"),

    ("QA check skips the reviewer check with a step condition", QA, "workflows",
     "      - name: Check the qa-snapshot environment requires a reviewer\n",
     "      - name: Check the qa-snapshot environment requires a reviewer\n        if: false\n"),
    # Job-level settings, which every check on the steps reads straight past.
    ("CI skips the unit suites' job, so the run concludes success without them", CI, "workflows",
     "  build:\n    name: Build & Test\n", "  build:\n    name: Build & Test\n    if: false\n"),

    ("CI runs the instrumented job's steps without -e", CI, "workflows",
     "  instrumented:\n", "  instrumented:\n    defaults:\n      run:\n        shell: bash {0}\n"),

    ("CI exits a unit suite step before it runs anything", CI, "workflows",
     "        run: ./gradlew :core:test :payin:test :telemetry:test :testutils:test\n",
     "        run: |\n          exit 0\n          ./gradlew :core:test :payin:test :telemetry:test :testutils:test\n"),

    ("QA check runs its guards without -e", QA, "workflows",
     "    name: Check the commit can be published\n",
     "    name: Check the commit can be published\n    defaults:\n      run:\n        shell: bash {0}\n"),

    ("QA check lets the publish run behind a refusal", QA, "workflows",
     "    name: Check the commit can be published\n",
     "    name: Check the commit can be published\n    continue-on-error: true\n"),

    ("QA publish runs in somebody else's container beside the token", QA, "workflows",
     "    name: Publish a QA snapshot\n", "    name: Publish a QA snapshot\n    container: ubuntu:22.04\n"),

    ("QA subject check exits before it compares", QA, "workflows",
     '          claims=$(curl -sSf -H "Authorization: bearer $ACTIONS_ID_TOKEN_REQUEST_TOKEN" \\\n'
     '            "$ACTIONS_ID_TOKEN_REQUEST_URL&audience=sts.amazonaws.com" |\n'
     "            python3 -c 'import base64,json,sys; t=json.load(sys.stdin)[\"value\"].split(\".\")[1]; print(base64.urlsafe_b64decode(t + \"=\" * (-len(t) % 4)).decode())')\n"
     "          sub=$(printf '%s' \"$claims\" | python3 -c 'import json,sys; print(json.load(sys.stdin)[\"sub\"])')\n"
     '          echo "subject presented: $sub"\n          if [ "$sub" != "$EXPECTED" ]; then\n'
     '            echo "::error::this run presents \'$sub\', and the snapshot role grants',
     '          exit 0\n          claims=$(curl -sSf -H "Authorization: bearer $ACTIONS_ID_TOKEN_REQUEST_TOKEN" \\\n'
     '            "$ACTIONS_ID_TOKEN_REQUEST_URL&audience=sts.amazonaws.com" |\n'
     "            python3 -c 'import base64,json,sys; t=json.load(sys.stdin)[\"value\"].split(\".\")[1]; print(base64.urlsafe_b64decode(t + \"=\" * (-len(t) % 4)).decode())')\n"
     "          sub=$(printf '%s' \"$claims\" | python3 -c 'import json,sys; print(json.load(sys.stdin)[\"sub\"])')\n"
     '          echo "subject presented: $sub"\n          if [ "$sub" != "$EXPECTED" ]; then\n'
     '            echo "::error::this run presents \'$sub\', and the snapshot role grants'),

    ("Release exits the version read before it reads anything", RELEASE, "workflows",
     "          version=$(sed -n 's/^payabli.version=//p' gradle.properties)\n          release=",
     "          exit 0\n          version=$(sed -n 's/^payabli.version=//p' gradle.properties)\n          release="),

    ("Release exits the CI check before it asks", RELEASE, "workflows",
     '          passed=$(gh run list',
     '          exit 0\n          passed=$(gh run list'),

    ("The QA publish stops waiting for the suites", QA, "workflows",
     "    needs: [check, test, build]\n", "    needs: [check, build]\n"),

    # Gradle beside the token is a build script or a dependency able to reach it.
    ("QA publish runs Gradle beside the publishing token", QA, "workflows",
     "      # For the uploader, and the tags the step below reads: this workflow's own commit, not the one being\n      # published.\n",
     "      - run: ./gradlew help\n      # For the uploader, and the tags the step below reads: this workflow's own commit, not the one being\n      # published.\n"),

    ("QA publish leaves the checkout's credential beside the token", QA, "workflows",
     "      # For the uploader, and the tags the step below reads: this workflow's own commit, not the one being\n      # published.\n"
     "      - uses: actions/checkout@PIN\n        with:\n          fetch-depth: 0\n          persist-credentials: false\n",
     "      # For the uploader, and the tags the step below reads: this workflow's own commit, not the one being\n      # published.\n"
     "      - uses: actions/checkout@PIN\n        with:\n          fetch-depth: 0\n"),

    ("QA upload is handed a literal version rather than the check's stamp", QA, "workflows",
     "          VERSION: ${{ needs.check.outputs.version }}\n          ROLE_ARN",
     "          VERSION: 0.0.2-QA.20260101000000\n          ROLE_ARN"),

    ("QA run's page names the commit and not the version the approval publishes", QA, "workflows",
     'echo "Publishing \\`$version\\` from', 'echo "Publishing from'),
    ("QA run's page escapes the version, so the page prints its name", QA, "workflows",
     'echo "Publishing \\`$version\\` from', 'echo "Publishing \\`\\$version\\` from'),
    ("QA run's page line is sent to stderr from inside the group", QA, "workflows",
     'which is also the commit this workflow and its uploader run from:"\n',
     'which is also the commit this workflow and its uploader run from:" >&2\n'),
    ("QA run's page names a version other than the one handed on", QA, "workflows",
     "          done\n          # On the run's page", "          done\n          version=latest\n          # On the run's page"),
    ("QA publish single-quotes the version, so the page prints its name", QA, "workflows",
     '            echo "Published \\`$VERSION\\` to \\`/maven-qa\\`."',
     "            echo 'Published \\`$VERSION\\` to /maven-qa.'"),
    ("QA run's page names a commit other than the one dispatched", QA, "workflows",
     "        id: name\n        env:\n          COMMIT: ${{ inputs.commit }}\n",
     "        id: name\n        env:\n          COMMIT: ${{ github.event.before }}\n"),
    ("QA publish names the version on the run's page before the upload has finished", QA, "workflows",
     "          python3 .github/scripts/publish_staging.py --prefix maven-qa --version \"$VERSION\"\n\n"
     "      - name: Name the published version on the run's page\n"
     "        env:\n          VERSION: ${{ needs.check.outputs.version }}\n"
     "        run: |\n          {\n            echo\n            echo \"Published \\`$VERSION\\` to \\`/maven-qa\\`.\"\n"
     "          } >> \"$GITHUB_STEP_SUMMARY\"\n",
     "          echo \"Published \\`$VERSION\\` to \\`/maven-qa\\`.\" >> \"$GITHUB_STEP_SUMMARY\"\n"
     "          python3 .github/scripts/publish_staging.py --prefix maven-qa --version \"$VERSION\"\n"),
    ("QA publish names a literal version on the run's page", QA, "workflows",
     "            echo \"Published \\`$VERSION\\` to", "            echo \"Published \\`0.0.2-QA.20260101000000\\` to"),

    ("QA check hands on a literal version rather than its stamp", QA, "workflows",
     "      version: ${{ steps.name.outputs.version }}\n", "      version: 0.0.2-QA.20260101000000\n"),

    ("QA publish uploads a tree other than the one the build kept", QA, "workflows",
     "      - uses: actions/download-artifact@PIN\n        with:\n          name: staging-repo\n",
     "      - uses: actions/download-artifact@PIN\n        with:\n          name: staging-repo-rebuilt\n"),

    # Release and hotfix branches. CI and the gate run there, and a release is cut from a commit on its own
    # version's branch, with every earlier release already in main. Each mutation below releases a commit
    # nobody tested there, under a number it was not worked as, or ahead of a release main never received.
    ("CI stops running on pushes to hotfix branches", CI, "workflows",
     "  push:\n    branches: [main, 'release/**', 'hotfix/**']\n",
     "  push:\n    branches: [main, 'release/**']\n"),

    ("CI stops running on pull requests into release branches", CI, "workflows",
     "  pull_request:\n    branches: [main, 'release/**', 'hotfix/**']\n",
     "  pull_request:\n    branches: [main, 'hotfix/**']\n"),

    ("The gate stops running on pull requests into release branches", PUBLIC_SURFACE, "workflows",
     "    branches: [main, 'release/**', 'hotfix/**']\n", "    branches: [main]\n"),

    ("Release no longer accepts a commit on its hotfix branch", RELEASE, "workflows",
     'for candidate in "release/$VERSION" "hotfix/$VERSION"; do',
     'for candidate in "release/$VERSION"; do'),

    ("Release accepts a commit on one fixed release branch, whatever version it declares", RELEASE, "workflows",
     'for candidate in "release/$VERSION" "hotfix/$VERSION"; do',
     'for candidate in "release/0.2.0" "hotfix/$VERSION"; do'),

    ("Release checks CI on main rather than on the branch the commit is on", RELEASE, "workflows",
     "          BRANCH: ${{ steps.branch.outputs.branch }}\n", "          BRANCH: main\n"),

    ("Release counts a tag that is not a release as the newest release", RELEASE, "workflows",
     "          VERSION: ${{ steps.version.outputs.version }}\n        run: |\n"
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     "          newest=$(git for-each-ref --format='%(refname:strip=2)' refs/tags | sed -nE \"/$release/p\" | sort -V",
     "          VERSION: ${{ steps.version.outputs.version }}\n        run: |\n"
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     "          newest=$(git for-each-ref --format='%(refname:strip=2)' refs/tags | sort -V"),

    ("Release refuses a version above the newest release and accepts one below it", RELEASE, "workflows",
     "          VERSION: ${{ steps.version.outputs.version }}\n        run: |\n"
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     "          newest=$(git for-each-ref --format='%(refname:strip=2)' refs/tags | sed -nE \"/$release/p\" | sort -V | tail -n 1)\n"
     "          if [ -n \"$newest\" ] && [ \"$(printf '%s\\n%s\\n' \"$newest\" \"$VERSION\" | sort -V | tail -n 1)\" != \"$VERSION\" ]; then",
     "          VERSION: ${{ steps.version.outputs.version }}\n        run: |\n"
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     "          newest=$(git for-each-ref --format='%(refname:strip=2)' refs/tags | sed -nE \"/$release/p\" | sort -V | tail -n 1)\n"
     "          if [ -n \"$newest\" ] && [ \"$(printf '%s\\n%s\\n' \"$newest\" \"$VERSION\" | sort -V | tail -n 1)\" = \"$VERSION\" ]; then"),

    ("Release tags without refusing a version below the newest release again", RELEASE, "workflows",
     "          VERSION: ${{ needs.check.outputs.version }}\n        run: |\n"
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     "          newest=",
     "          VERSION: ${{ needs.check.outputs.version }}\n        run: |\n"
     "          exit 0\n"
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     "          newest="),

    ("Release checks the newest release again against the run's own version", RELEASE, "workflows",
     "      - name: Check the version is not below the newest release\n        env:\n"
     "          VERSION: ${{ needs.check.outputs.version }}\n",
     "      - name: Check the version is not below the newest release\n        env:\n"
     "          VERSION: 9.9.9\n"),

    ('Release refuses an earlier release that is in main and accepts one that is not', RELEASE, "workflows",
     '      - name: Check every earlier release is in main and in the commit\n'
     '        env:\n'
     '          COMMIT: ${{ inputs.commit }}\n'
     '          VERSION: ${{ steps.version.outputs.version }}\n'
     '        run: |\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          for tag in $(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p"); do\n'
     '            tagged=$(git rev-parse "refs/tags/$tag^{commit}")\n'
     '            if [ "$tag" != "$VERSION" ] && [ "$(printf \'%s\\n%s\\n\' "$tag" "$VERSION" | sort -V | head -n 1)" = "$tag" ]; then\n'
     '              if [ "$(git merge-base "$tagged" refs/remotes/origin/main)" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in main: its release or hotfix branch has not merged back with a merge commit."\n'
     '                exit 1\n'
     '              fi\n'
     '              if [ "$(git merge-base "$tagged" "$COMMIT")" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in $COMMIT: merge main into the branch and pass CI there before cutting $VERSION."\n'
     '                exit 1\n'
     '              fi\n'
     '            fi\n'
     '          done\n',
     '      - name: Check every earlier release is in main and in the commit\n'
     '        env:\n'
     '          COMMIT: ${{ inputs.commit }}\n'
     '          VERSION: ${{ steps.version.outputs.version }}\n'
     '        run: |\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          for tag in $(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p"); do\n'
     '            tagged=$(git rev-parse "refs/tags/$tag^{commit}")\n'
     '            if [ "$tag" != "$VERSION" ] && [ "$(printf \'%s\\n%s\\n\' "$tag" "$VERSION" | sort -V | head -n 1)" = "$tag" ]; then\n'
     '              if [ "$(git merge-base "$tagged" refs/remotes/origin/main)" = "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in main: its release or hotfix branch has not merged back with a merge commit."\n'
     '                exit 1\n'
     '              fi\n'
     '              if [ "$(git merge-base "$tagged" "$COMMIT")" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in $COMMIT: merge main into the branch and pass CI there before cutting $VERSION."\n'
     '                exit 1\n'
     '              fi\n'
     '            fi\n'
     '          done\n'),

    ('Release requires a later release in main as well as an earlier one', RELEASE, "workflows",
     '      - name: Check every earlier release is in main and in the commit\n'
     '        env:\n'
     '          COMMIT: ${{ inputs.commit }}\n'
     '          VERSION: ${{ steps.version.outputs.version }}\n'
     '        run: |\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          for tag in $(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p"); do\n'
     '            tagged=$(git rev-parse "refs/tags/$tag^{commit}")\n'
     '            if [ "$tag" != "$VERSION" ] && [ "$(printf \'%s\\n%s\\n\' "$tag" "$VERSION" | sort -V | head -n 1)" = "$tag" ]; then\n'
     '              if [ "$(git merge-base "$tagged" refs/remotes/origin/main)" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in main: its release or hotfix branch has not merged back with a merge commit."\n'
     '                exit 1\n'
     '              fi\n'
     '              if [ "$(git merge-base "$tagged" "$COMMIT")" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in $COMMIT: merge main into the branch and pass CI there before cutting $VERSION."\n'
     '                exit 1\n'
     '              fi\n'
     '            fi\n'
     '          done\n',
     '      - name: Check every earlier release is in main and in the commit\n'
     '        env:\n'
     '          COMMIT: ${{ inputs.commit }}\n'
     '          VERSION: ${{ steps.version.outputs.version }}\n'
     '        run: |\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          for tag in $(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p"); do\n'
     '            tagged=$(git rev-parse "refs/tags/$tag^{commit}")\n'
     '            if [ "$tag" != "$VERSION" ] && [ "$(printf \'%s\\n%s\\n\' "$tag" "$VERSION" | sort -V | tail -n 1)" = "$tag" ]; then\n'
     '              if [ "$(git merge-base "$tagged" refs/remotes/origin/main)" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in main: its release or hotfix branch has not merged back with a merge commit."\n'
     '                exit 1\n'
     '              fi\n'
     '              if [ "$(git merge-base "$tagged" "$COMMIT")" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in $COMMIT: merge main into the branch and pass CI there before cutting $VERSION."\n'
     '                exit 1\n'
     '              fi\n'
     '            fi\n'
     '          done\n'),

    ('Release cuts a commit that lacks an earlier release main already holds', RELEASE, "workflows",
     '      - name: Check every earlier release is in main and in the commit\n'
     '        env:\n'
     '          COMMIT: ${{ inputs.commit }}\n'
     '          VERSION: ${{ steps.version.outputs.version }}\n'
     '        run: |\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          for tag in $(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p"); do\n'
     '            tagged=$(git rev-parse "refs/tags/$tag^{commit}")\n'
     '            if [ "$tag" != "$VERSION" ] && [ "$(printf \'%s\\n%s\\n\' "$tag" "$VERSION" | sort -V | head -n 1)" = "$tag" ]; then\n'
     '              if [ "$(git merge-base "$tagged" refs/remotes/origin/main)" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in main: its release or hotfix branch has not merged back with a merge commit."\n'
     '                exit 1\n'
     '              fi\n'
     '              if [ "$(git merge-base "$tagged" "$COMMIT")" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in $COMMIT: merge main into the branch and pass CI there before cutting $VERSION."\n'
     '                exit 1\n'
     '              fi\n'
     '            fi\n'
     '          done\n',
     '      - name: Check every earlier release is in main and in the commit\n'
     '        env:\n'
     '          COMMIT: ${{ inputs.commit }}\n'
     '          VERSION: ${{ steps.version.outputs.version }}\n'
     '        run: |\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          for tag in $(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p"); do\n'
     '            tagged=$(git rev-parse "refs/tags/$tag^{commit}")\n'
     '            if [ "$tag" != "$VERSION" ] && [ "$(printf \'%s\\n%s\\n\' "$tag" "$VERSION" | sort -V | head -n 1)" = "$tag" ]; then\n'
     '              if [ "$(git merge-base "$tagged" refs/remotes/origin/main)" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in main: its release or hotfix branch has not merged back with a merge commit."\n'
     '                exit 1\n'
     '              fi\n'
     '              if [ "$(git merge-base "$tagged" "$COMMIT")" = "$COMMIT" ]; then\n'
     '                echo "::error::release $tag is not in $COMMIT: merge main into the branch and pass CI there before cutting $VERSION."\n'
     '                exit 1\n'
     '              fi\n'
     '            fi\n'
     '          done\n'),

    ('Release tags while an earlier release cut during the approval is not in main', RELEASE, "workflows",
     '      - name: Check again that every earlier release is in main and in the commit\n'
     '        env:\n'
     '          COMMIT: ${{ needs.check.outputs.commit }}\n'
     '          VERSION: ${{ needs.check.outputs.version }}\n'
     '        run: |\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          for tag in $(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p"); do\n'
     '            tagged=$(git rev-parse "refs/tags/$tag^{commit}")\n'
     '            if [ "$tag" != "$VERSION" ] && [ "$(printf \'%s\\n%s\\n\' "$tag" "$VERSION" | sort -V | head -n 1)" = "$tag" ]; then\n'
     '              if [ "$(git merge-base "$tagged" refs/remotes/origin/main)" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in main: its release or hotfix branch has not merged back with a merge commit."\n'
     '                exit 1\n'
     '              fi\n'
     '              if [ "$(git merge-base "$tagged" "$COMMIT")" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in $COMMIT: merge main into the branch and pass CI there before cutting $VERSION."\n'
     '                exit 1\n'
     '              fi\n'
     '            fi\n'
     '          done\n',
     '      - name: Check again that every earlier release is in main and in the commit\n'
     '        env:\n'
     '          COMMIT: ${{ needs.check.outputs.commit }}\n'
     '          VERSION: ${{ needs.check.outputs.version }}\n'
     '        run: |\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          for tag in $(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p"); do\n'
     '            tagged=$(git rev-parse "refs/tags/$tag^{commit}")\n'
     '            if [ "$tag" != "$VERSION" ] && [ "$(printf \'%s\\n%s\\n\' "$tag" "$VERSION" | sort -V | head -n 1)" = "$tag" ]; then\n'
     '              if [ "$(git merge-base "$tagged" refs/remotes/origin/main)" = "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in main: its release or hotfix branch has not merged back with a merge commit."\n'
     '                exit 1\n'
     '              fi\n'
     '              if [ "$(git merge-base "$tagged" "$COMMIT")" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in $COMMIT: merge main into the branch and pass CI there before cutting $VERSION."\n'
     '                exit 1\n'
     '              fi\n'
     '            fi\n'
     '          done\n'),

    ('Release tags a commit that lacks an earlier release cut during the approval', RELEASE, "workflows",
     '      - name: Check again that every earlier release is in main and in the commit\n'
     '        env:\n'
     '          COMMIT: ${{ needs.check.outputs.commit }}\n'
     '          VERSION: ${{ needs.check.outputs.version }}\n'
     '        run: |\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          for tag in $(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p"); do\n'
     '            tagged=$(git rev-parse "refs/tags/$tag^{commit}")\n'
     '            if [ "$tag" != "$VERSION" ] && [ "$(printf \'%s\\n%s\\n\' "$tag" "$VERSION" | sort -V | head -n 1)" = "$tag" ]; then\n'
     '              if [ "$(git merge-base "$tagged" refs/remotes/origin/main)" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in main: its release or hotfix branch has not merged back with a merge commit."\n'
     '                exit 1\n'
     '              fi\n'
     '              if [ "$(git merge-base "$tagged" "$COMMIT")" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in $COMMIT: merge main into the branch and pass CI there before cutting $VERSION."\n'
     '                exit 1\n'
     '              fi\n'
     '            fi\n'
     '          done\n',
     '      - name: Check again that every earlier release is in main and in the commit\n'
     '        env:\n'
     '          COMMIT: ${{ needs.check.outputs.commit }}\n'
     '          VERSION: ${{ needs.check.outputs.version }}\n'
     '        run: |\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          for tag in $(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p"); do\n'
     '            tagged=$(git rev-parse "refs/tags/$tag^{commit}")\n'
     '            if [ "$tag" != "$VERSION" ] && [ "$(printf \'%s\\n%s\\n\' "$tag" "$VERSION" | sort -V | head -n 1)" = "$tag" ]; then\n'
     '              if [ "$(git merge-base "$tagged" refs/remotes/origin/main)" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in main: its release or hotfix branch has not merged back with a merge commit."\n'
     '                exit 1\n'
     '              fi\n'
     '              if [ "$(git merge-base "$tagged" "$COMMIT")" = "$COMMIT" ]; then\n'
     '                echo "::error::release $tag is not in $COMMIT: merge main into the branch and pass CI there before cutting $VERSION."\n'
     '                exit 1\n'
     '              fi\n'
     '            fi\n'
     '          done\n'),

    ("Release checks the earlier releases again against main's head rather than the approved commit", RELEASE, "workflows",
     '      - name: Check again that every earlier release is in main and in the commit\n'
     '        env:\n'
     '          COMMIT: ${{ needs.check.outputs.commit }}\n'
     '          VERSION: ${{ needs.check.outputs.version }}\n'
     '        run: |\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          for tag in $(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p"); do\n'
     '            tagged=$(git rev-parse "refs/tags/$tag^{commit}")\n'
     '            if [ "$tag" != "$VERSION" ] && [ "$(printf \'%s\\n%s\\n\' "$tag" "$VERSION" | sort -V | head -n 1)" = "$tag" ]; then\n'
     '              if [ "$(git merge-base "$tagged" refs/remotes/origin/main)" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in main: its release or hotfix branch has not merged back with a merge commit."\n'
     '                exit 1\n'
     '              fi\n'
     '              if [ "$(git merge-base "$tagged" "$COMMIT")" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in $COMMIT: merge main into the branch and pass CI there before cutting $VERSION."\n'
     '                exit 1\n'
     '              fi\n'
     '            fi\n'
     '          done\n',
     '      - name: Check again that every earlier release is in main and in the commit\n'
     '        env:\n'
     '          COMMIT: ${{ github.sha }}\n'
     '          VERSION: ${{ needs.check.outputs.version }}\n'
     '        run: |\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          for tag in $(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p"); do\n'
     '            tagged=$(git rev-parse "refs/tags/$tag^{commit}")\n'
     '            if [ "$tag" != "$VERSION" ] && [ "$(printf \'%s\\n%s\\n\' "$tag" "$VERSION" | sort -V | head -n 1)" = "$tag" ]; then\n'
     '              if [ "$(git merge-base "$tagged" refs/remotes/origin/main)" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in main: its release or hotfix branch has not merged back with a merge commit."\n'
     '                exit 1\n'
     '              fi\n'
     '              if [ "$(git merge-base "$tagged" "$COMMIT")" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in $COMMIT: merge main into the branch and pass CI there before cutting $VERSION."\n'
     '                exit 1\n'
     '              fi\n'
     '            fi\n'
     '          done\n'),

    ('Release skips the second merge-back check', RELEASE, "workflows",
     '      - name: Check again that every earlier release is in main and in the commit\n'
     '        env:\n'
     '          COMMIT: ${{ needs.check.outputs.commit }}\n'
     '          VERSION: ${{ needs.check.outputs.version }}\n'
     '        run: |\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          for tag in $(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p"); do\n'
     '            tagged=$(git rev-parse "refs/tags/$tag^{commit}")\n'
     '            if [ "$tag" != "$VERSION" ] && [ "$(printf \'%s\\n%s\\n\' "$tag" "$VERSION" | sort -V | head -n 1)" = "$tag" ]; then\n'
     '              if [ "$(git merge-base "$tagged" refs/remotes/origin/main)" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in main: its release or hotfix branch has not merged back with a merge commit."\n'
     '                exit 1\n'
     '              fi\n'
     '              if [ "$(git merge-base "$tagged" "$COMMIT")" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in $COMMIT: merge main into the branch and pass CI there before cutting $VERSION."\n'
     '                exit 1\n'
     '              fi\n'
     '            fi\n'
     '          done\n',
     '      - name: Check again that every earlier release is in main and in the commit\n'
     '        env:\n'
     '          COMMIT: ${{ needs.check.outputs.commit }}\n'
     '          VERSION: ${{ needs.check.outputs.version }}\n'
     '        run: |\n'
     '          exit 0\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          for tag in $(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p"); do\n'
     '            tagged=$(git rev-parse "refs/tags/$tag^{commit}")\n'
     '            if [ "$tag" != "$VERSION" ] && [ "$(printf \'%s\\n%s\\n\' "$tag" "$VERSION" | sort -V | head -n 1)" = "$tag" ]; then\n'
     '              if [ "$(git merge-base "$tagged" refs/remotes/origin/main)" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in main: its release or hotfix branch has not merged back with a merge commit."\n'
     '                exit 1\n'
     '              fi\n'
     '              if [ "$(git merge-base "$tagged" "$COMMIT")" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in $COMMIT: merge main into the branch and pass CI there before cutting $VERSION."\n'
     '                exit 1\n'
     '              fi\n'
     '            fi\n'
     '          done\n'),

    ("Release reads main through a short name a tag can shadow", RELEASE, "workflows",
     '      - name: Check every earlier release is in main and in the commit\n'
     '        env:\n'
     '          COMMIT: ${{ inputs.commit }}\n'
     '          VERSION: ${{ steps.version.outputs.version }}\n'
     '        run: |\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          for tag in $(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p"); do\n'
     '            tagged=$(git rev-parse "refs/tags/$tag^{commit}")\n'
     '            if [ "$tag" != "$VERSION" ] && [ "$(printf \'%s\\n%s\\n\' "$tag" "$VERSION" | sort -V | head -n 1)" = "$tag" ]; then\n'
     '              if [ "$(git merge-base "$tagged" refs/remotes/origin/main)" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in main: its release or hotfix branch has not merged back with a merge commit."\n'
     '                exit 1\n'
     '              fi\n'
     '              if [ "$(git merge-base "$tagged" "$COMMIT")" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in $COMMIT: merge main into the branch and pass CI there before cutting $VERSION."\n'
     '                exit 1\n'
     '              fi\n'
     '            fi\n'
     '          done\n',
     '      - name: Check every earlier release is in main and in the commit\n'
     '        env:\n'
     '          COMMIT: ${{ inputs.commit }}\n'
     '          VERSION: ${{ steps.version.outputs.version }}\n'
     '        run: |\n'
     "          release='^(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$'\n"
     '          for tag in $(git for-each-ref --format=\'%(refname:strip=2)\' refs/tags | sed -nE "/$release/p"); do\n'
     '            tagged=$(git rev-parse "refs/tags/$tag^{commit}")\n'
     '            if [ "$tag" != "$VERSION" ] && [ "$(printf \'%s\\n%s\\n\' "$tag" "$VERSION" | sort -V | head -n 1)" = "$tag" ]; then\n'
     '              if [ "$(git merge-base "$tagged" origin/main)" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in main: its release or hotfix branch has not merged back with a merge commit."\n'
     '                exit 1\n'
     '              fi\n'
     '              if [ "$(git merge-base "$tagged" "$COMMIT")" != "$tagged" ]; then\n'
     '                echo "::error::release $tag is not in $COMMIT: merge main into the branch and pass CI there before cutting $VERSION."\n'
     '                exit 1\n'
     '              fi\n'
     '            fi\n'
     '          done\n'),

    ("Release checks out main by branch, which pins origin/main to the dispatch-time commit", RELEASE, "workflows",
     "          ref: ${{ github.sha }}\n          fetch-depth: 0\n          persist-credentials: false\n",
     "          fetch-depth: 0\n          persist-credentials: false\n"),

    ("Release's second merge-back check drifts from the first", RELEASE, "workflows",
     "          COMMIT: ${{ needs.check.outputs.commit }}\n          VERSION: ${{ needs.check.outputs.version }}\n"
     "        run: |\n          release=",
     "          COMMIT: ${{ needs.check.outputs.commit }}\n          VERSION: ${{ needs.check.outputs.version }}\n"
     "        run: |\n          # drifted\n          release="),

    ("Release's second newest-release check drifts from the first", RELEASE, "workflows",
     "        env:\n          VERSION: ${{ needs.check.outputs.version }}\n        run: |\n          release=",
     "        env:\n          VERSION: ${{ needs.check.outputs.version }}\n        run: |\n          # drifted\n          release="),

    ("Release passes a commit on any earlier green run, though its latest run on the branch failed", RELEASE, "workflows",
     '--branch "$BRANCH" --limit 1 --json conclusion',
     '--branch "$BRANCH" --json conclusion'),

    ("Release's check lets a spent version through to the approval", RELEASE, "workflows",
     "          COMMIT: ${{ inputs.commit }}\n          VERSION: ${{ steps.version.outputs.version }}\n        run: |\n          tagged=\n",
     "          COMMIT: ${{ inputs.commit }}\n          VERSION: ${{ steps.version.outputs.version }}\n        run: |\n          exit 0\n          tagged=\n"),

    ("Release's check lets a version tagged on another commit through", RELEASE, "workflows",
     '          COMMIT: ${{ inputs.commit }}\n'
     '          VERSION: ${{ steps.version.outputs.version }}\n'
     '        run: |\n'
     '          tagged=\n'
     '          if [ -n "$(git tag --list "$VERSION")" ]; then\n'
     '            tagged=$(git rev-parse "refs/tags/$VERSION^{commit}")\n'
     '          fi\n'
     '          if [ -n "$tagged" ] && [ "$tagged" != "$COMMIT" ]; then\n'
     '            echo "::error::tag $VERSION already names $tagged, not $COMMIT. Take the next version."\n'
     '            exit 1\n',
     '          COMMIT: ${{ inputs.commit }}\n'
     '          VERSION: ${{ steps.version.outputs.version }}\n'
     '        run: |\n'
     '          tagged=\n'
     '          if [ -n "$(git tag --list "$VERSION")" ]; then\n'
     '            tagged=$(git rev-parse "refs/tags/$VERSION^{commit}")\n'
     '          fi\n'
     '          if [ -n "$tagged" ] && [ "$tagged" = "$COMMIT" ]; then\n'
     '            echo "::error::tag $VERSION already names $tagged, not $COMMIT. Take the next version."\n'
     '            exit 1\n'),

    ("Release's build reads the version again, a check that cannot fail", RELEASE, "workflows",
     "      - name: Public surface\n",
     "      - name: Read the version again\n        run: sed -n 's/^payabli.version=//p' gradle.properties\n\n      - name: Public surface\n"),

    ("The qa live run reads the sandbox credentials", LIVE_QA, "workflows",
     "      secrets-suffix: QA\n", "      secrets-suffix: SBX\n"),

    # Run 40999428148: a caller that passes nothing leaves every environment secret empty, with no error.
    ("The sandbox live caller stops passing its secrets, so the run reads empty values", LIVE_SANDBOX, "workflows",
     "    secrets:\n      PAYABLI_CLIENT_ID_SBX: ${{ secrets.PAYABLI_CLIENT_ID_SBX }}\n", "    with_secrets_dropped:\n"),

    # The called job's environment secret wins over the value passed under its name, so this run would still
    # read the sandbox entry point. What it breaks is the review: the caller no longer says what it reads.
    ("The sandbox live caller writes the qa secret under a sandbox name", LIVE_SANDBOX, "workflows",
     "      PAYABLI_ENTRY_SBX: ${{ secrets.PAYABLI_ENTRY_SBX }}", "      PAYABLI_ENTRY_SBX: ${{ secrets.PAYABLI_ENTRY_QA }}"),

    ("Another workflow calls the live flows and passes them a secret", CI, "workflows",
     "jobs:\n",
     "jobs:\n  stray:\n    uses: ./.github/workflows/live-flows.yml\n    secrets:\n"
     "      PAYABLI_ENTRY_PROD: ${{ secrets.PAYABLI_ENTRY_PROD }}\n"),

    ("The qa live caller passes every secret it can reach", LIVE_QA, "workflows",
     "    secrets:\n      PAYABLI_CLIENT_ID_QA: ${{ secrets.PAYABLI_CLIENT_ID_QA }}\n",
     "    secrets: inherit\n    unused:\n      PAYABLI_CLIENT_ID_QA: ${{ secrets.PAYABLI_CLIENT_ID_QA }}\n"),

    ("The live flows read their credentials without the environment", LIVE_FLOWS, "workflows",
     "    # The client credentials are environment secrets, released only to a run on main, release/* or hotfix/*.\n    environment: ci-protected\n", ""),

    ("The analysis lets the branch's properties choose the server", SONAR, "workflows",
     '          trusted="-Dsonar.host.url=https://sonarcloud.io"\n', '          trusted=""\n'),

    ("The analysis builds the tree it reads", SONAR, "workflows",
     "      - name: Check the instrumented coverage arrived\n",
     "      - name: Build\n        run: ./gradlew assembleDebug\n\n      - name: Check the instrumented coverage arrived\n"),

    ("The analysis checks out main rather than the revision CI tested", SONAR, "workflows",
     "          ref: ${{ github.event.workflow_run.head_sha }}\n          fetch-depth: 0\n          persist-credentials: false\n",
     "          fetch-depth: 0\n          persist-credentials: false\n"),

    ("The analysis scans a revision that is no longer the newest", SONAR, "workflows",
     "        if: steps.newest.outputs.newest == 'true'\n        uses: SonarSource",
     "        uses: SonarSource"),

    ("CI runs the analysis itself again, with the token", CI, "workflows",
     "  card-present:\n    name: Build & Test (card-present)\n",
     "  sonar:\n    runs-on: ubuntu-latest\n    env:\n      SONAR_TOKEN: ${{ secrets.SONAR_TOKEN }}\n    steps:\n      - run: ./gradlew sonar\n\n  card-present:\n    name: Build & Test (card-present)\n"),

    ("The harness checks out on a moving tag", SCRIPTS, "workflows",
     "      - uses: actions/checkout@PIN\n\n      # The workflow checks parse YAML",
     "      - uses: actions/checkout@v7\n\n      # The workflow checks parse YAML"),

    ("A Dependabot pull request is analysed when a maintainer pushes to it, and its card-present reports are missing",
     SONAR, "workflows",
     '            if [ "$author" = "dependabot[bot]" ]; then\n',
     '            if false; then\n'),

    ("The analysis takes the pull request's author from the wrong field", SONAR, "workflows",
     "--jq '\"\\(.head.sha) \\(.user.login)\"'",
     "--jq '\"\\(.head.sha) \\(.head.user.login)\"'"),

    ("The build job tests the merge commit again, so Sonar reads other source than it built", CI,
     "workflows",
     "fetch-depth: 0\n          # A pull request builds its head, not GitHub's merge commit: Sonar is handed only the head, and the\n          # classes and coverage it reads have to come from the tree it analyses.\n          ref: ${{ github.event.pull_request.head.sha || github.sha }}\n",
     "fetch-depth: 0\n"),

    ("The instrumented job tests the merge commit again", CI, "workflows",
     "      EMULATOR_ARCH: x86_64\n    steps:\n      - uses: actions/checkout@PIN\n        with:\n          fetch-depth: 0\n          ref: ${{ github.event.pull_request.head.sha || github.sha }}\n",
     "      EMULATOR_ARCH: x86_64\n    steps:\n      - uses: actions/checkout@PIN\n        with:\n          fetch-depth: 0\n"),

    ("The card-present job tests the merge commit again", CI, "workflows",
     "PAYABLI_MAVEN_PW_PROD }}\n    steps:\n      - uses: actions/checkout@PIN\n        with:\n          fetch-depth: 0\n          ref: ${{ github.event.pull_request.head.sha || github.sha }}\n",
     "PAYABLI_MAVEN_PW_PROD }}\n    steps:\n      - uses: actions/checkout@PIN\n        with:\n          fetch-depth: 0\n"),

    ("Sabotage shards are numbered by hand, so a shard listed twice leaves another's rows untested", SCRIPTS,
     "workflows",
     "--shard ${{ strategy.job-index }}/${{ strategy.job-total }}",
     "--shard ${{ matrix.shard }}/6"),

    ("The sabotage jobs drop their shard, so each runs every row", SCRIPTS, "workflows",
     " --shard ${{ strategy.job-index }}/${{ strategy.job-total }}\n", "\n"),

    ("The source-branch workflow drops its declared shell", SOURCE_BRANCH, "workflows",
     "defaults:\n  run:\n    shell: bash\n", ""),

    ("The nightly report drops its workflow-wide token, so it inherits the repository default", NIGHTLY_REPORT, "workflows",
     "permissions: {}\n", ""),

    ("Release lets the merge-back guard fail without failing the job", RELEASE, "workflows",
     "      - name: Check every earlier release is in main and in the commit\n",
     "      - name: Check every earlier release is in main and in the commit\n        continue-on-error: true\n"),

    ("Release checks the earlier releases against main's head rather than the named commit", RELEASE, "workflows",
     "      - name: Check every earlier release is in main and in the commit\n        env:\n"
     "          COMMIT: ${{ inputs.commit }}\n",
     "      - name: Check every earlier release is in main and in the commit\n        env:\n"
     "          COMMIT: ${{ github.sha }}\n"),

    # The source branch. A ruleset cannot name it, so this job is the whole rule.
    ("Source branch refuses a hotfix branch", SOURCE_BRANCH, "workflows",
     "            release/?*|hotfix/?*|dependabot/?*|ci/?*) ;;\n", "            release/?*|dependabot/?*|ci/?*) ;;\n"),

    ("Source branch refuses a Dependabot branch", SOURCE_BRANCH, "workflows",
     "            release/?*|hotfix/?*|dependabot/?*|ci/?*) ;;\n", "            release/?*|hotfix/?*|ci/?*) ;;\n"),

    ("Source branch refuses a ci branch", SOURCE_BRANCH, "workflows",
     "            release/?*|hotfix/?*|dependabot/?*|ci/?*) ;;\n", "            release/?*|hotfix/?*|dependabot/?*) ;;\n"),

    ("Source branch accepts any branch with a slash in it", SOURCE_BRANCH, "workflows",
     "            release/?*|hotfix/?*|dependabot/?*|ci/?*) ;;\n", "            */?*) ;;\n"),

    ("Source branch reports the rule and passes anyway", SOURCE_BRANCH, "workflows",
     "'$HEAD_REF'.\"\n              exit 1\n", "'$HEAD_REF'.\"\n              exit 0\n"),

    ("Source branch parses the branch name as shell", SOURCE_BRANCH, "workflows",
     '          case "$HEAD_REF" in\n', '          case "${{ github.head_ref }}" in\n'),

    ("Source branch misses a pull request retargeted to main", SOURCE_BRANCH, "workflows",
     "    types: [opened, synchronize, reopened, edited]\n", "    types: [opened, synchronize, reopened]\n"),

    ("Source branch is handed a token", SOURCE_BRANCH, "workflows",
     "permissions: {}\n", "permissions:\n  contents: read\n"),

    ("Source branch runs the pull request's own copy of itself", SOURCE_BRANCH, "workflows",
     "on:\n  pull_request_target:\n", "on:\n  pull_request:\n"),

    ("Source branch takes a fork's branch by its name", SOURCE_BRANCH, "workflows",
     '          if [ "$HEAD_REPO" != "$GITHUB_REPOSITORY" ]; then\n',
     '          if [ "$HEAD_REPO" = "$GITHUB_REPOSITORY" ] && [ -z "$HEAD_REPO" ]; then\n'),

    ("Release takes a branch whose name only starts with the version's for that branch", RELEASE, "workflows",
     "'$1 == ref { print $2 }'", "'index($1, ref) == 1 { print $2 }'"),

    ("The harness stops running when the source-branch rule changes", SCRIPTS, "workflows",
     "      - '.github/workflows/source-branch.yml'\n      # The harness reads the live workflows",
     "      # The harness reads the live workflows"),
]


def still_parses(path: Path) -> str:
    """Empty when the patched file is still the kind of file the harness can read, else why not.

    A mutation is meant to break a behaviour, not a parse: a file the harness cannot read would fail for the
    wrong reason and be scored as caught. Python gets the compiler, and YAML gets the same parser the checks
    read the document with, so a mutation that produces something they cannot load is reported as invalid
    rather than counted as a break they caught.

    A structural text check stood here while the harness had no parser, and it could only ask whether two
    keys were still present.
    """
    if path.suffix == ".py":
        try:
            py_compile.compile(str(path), doraise=True, cfile=str(WORK / "compile-probe.pyc"))
        except py_compile.PyCompileError as error:
            return f"patched file does not compile: {error}"
        return ""
    if path.suffix == ".sh":
        proc = subprocess.run(["bash", "-n", str(path)], capture_output=True, text=True)
        return f"patched script does not parse: {proc.stderr.strip()}" if proc.returncode else ""

    try:
        document = yaml.safe_load(path.read_text())
    except yaml.YAMLError as error:
        return f"patched workflow does not parse: {error}"
    if not isinstance(document, dict):
        return f"patched workflow is not a mapping: {type(document).__name__}"
    if "jobs" not in document:
        return "patched workflow lost its jobs block"
    if True not in document and "on" not in document:
        return "patched workflow lost its on block"
    return ""


def run_verify(half: str) -> tuple[int, int, str]:
    # Aimed at the copies, so the harness reads what this run mutated rather than what the repository holds.
    env = {**os.environ, "NIGHTLY_ONLY": half,
           "NIGHTLY_COLLECTOR": str(COLLECTOR), "NIGHTLY_POSTER": str(POSTER), "NIGHTLY_PACK": str(PACK),
           "NIGHTLY_WORKFLOWS": str(WORKFLOW_DIR), "NIGHTLY_LIVE_POSTER": str(LIVE_POSTER),
           "NIGHTLY_PUBLISHER": str(PUBLISHER), "NIGHTLY_MIRROR_SCRIPT": str(MIRROR_SCRIPT)}
    proc = subprocess.run([sys.executable, str(VERIFY)], capture_output=True, text=True, env=env)
    match = re.search(r"(\d+) passed, (\d+) failed", proc.stdout)
    if not match:
        return -1, -1, proc.stdout[-500:] + proc.stderr[-500:]
    return int(match.group(1)), int(match.group(2)), proc.stdout


# A row names a pinned action as `owner/action@PIN`, and the pin is read from the file the row targets. Quoting
# the SHA would leave every anchor matching nothing after a Dependabot bump. A pin that resolves to nothing leaves
# the token in place, so the anchor misses and the row reports itself invalid.
PIN_TOKEN = re.compile(r"([\w./-]+)@PIN")


def with_pins(text: str, source: str) -> str:
    def pin(match: re.Match) -> str:
        found = set(re.findall(rf"{re.escape(match.group(1))}@([0-9a-f]{{40}} # v[0-9.]+)", source))
        return f"{match.group(1)}@{found.pop()}" if len(found) == 1 else match.group(0)

    return PIN_TOKEN.sub(pin, text)


def shard(rows: list, spec: str) -> list | None:
    """The rows this run takes under `--shard INDEX/TOTAL`, or None when the spec is malformed.

    Row k goes to shard k % TOTAL, so shards 0 to TOTAL-1 together take every row exactly once.

    @param rows every mutation
    @param spec INDEX/TOTAL, zero-based, as `strategy.job-index` and `strategy.job-total` give it
    @return the rows for that shard, or None
    """
    match = re.fullmatch(r"(\d+)/(\d+)", spec)
    if not match:
        return None
    index, total = int(match.group(1)), int(match.group(2))
    if index >= total:
        return None
    return [row for k, row in enumerate(rows) if k % total == index]


def main() -> int:
    # A malformed spec runs nothing, which would pass with no row tested, so it is refused.
    spec = sys.argv[2] if len(sys.argv) == 3 and sys.argv[1] == "--shard" else "0/1" if len(sys.argv) == 1 else ""
    selected = shard(MUTATIONS, spec)
    if not selected:
        print(f"usage: sabotage.py [--shard INDEX/TOTAL], INDEX below TOTAL; got {sys.argv[1:]}")
        return 2
    print(f"Shard {spec}: {len(selected)} of {len(MUTATIONS)} rows")

    # The file in the working tree is the pristine copy: it is read for every anchor and is what each
    # mutated copy is restored from, and it is never written. Proving a fix red before it is green is a
    # separate exercise and belongs to verify.py, which takes NIGHTLY_COLLECTOR and NIGHTLY_POSTER for
    # exactly that; see README.md here for the recipe.
    pristine = dict(SOURCE)
    for target, source in SOURCE.items():
        shutil.copy(source, target)

    print("Baseline, unmodified:")
    for half in ("collector", "poster", "workflows", "live", "publisher", "mirror"):
        passed, failed, _ = run_verify(half)
        print(f"  {half}: {passed} passed, {failed} failed")
        if failed != 0:
            print("  ABORT: baseline is not green, so no sabotage result would mean anything.")
            return 1

    rows, invalid = [], []
    for description, path, half, anchor, replacement in selected:
        source = pristine[path].read_text()
        anchor, replacement = with_pins(anchor, source), with_pins(replacement, source)
        occurrences = source.count(anchor)
        if occurrences != 1:
            invalid.append((description, f"anchor matched {occurrences} times, expected exactly 1"))
            print(f"  INVALID  {description}: anchor matched {occurrences}x")
            continue

        path.write_text(source.replace(anchor, replacement))
        broken = still_parses(path)
        if broken:
            invalid.append((description, broken))
            print(f"  INVALID  {description}: {broken}")
            shutil.copy(pristine[path], path)
            continue

        passed, failed, output = run_verify(half)
        shutil.copy(pristine[path], path)

        if passed < 0:
            invalid.append((description, "harness produced no verdict"))
            print(f"  INVALID  {description}: no verdict")
            continue
        caught = [line.strip()[5:].strip() for line in output.splitlines() if line.strip().startswith("FAIL")]
        rows.append((description, failed, caught))
        flag = "ok " if failed > 0 else "MISS"
        print(f"  {flag}  {failed:>3} caught | {description}")

    # Restore and prove it.
    for path, backup in pristine.items():
        shutil.copy(backup, path)
    passed_c, failed_c, _ = run_verify("collector")
    passed_p, failed_p, _ = run_verify("poster")
    print(f"\nRestored: collector {passed_c} passed / {failed_c} failed, poster {passed_p} passed / {failed_p} failed")

    print("\n| Deliberate break, then reverted | Tests that caught it |")
    print("|---|---|")
    for description, failed, _ in rows:
        print(f"| {description} | {failed} |")

    missed = [r for r in rows if r[1] == 0]
    print(f"\n{len(rows)} breaks, {len(rows) - len(missed)} caught, {len(missed)} missed, {len(invalid)} invalid")
    for description, reason in invalid:
        print(f"  INVALID: {description} — {reason}")
    for description, _, _ in missed:
        print(f"  MISSED (a finding, not a footnote): {description}")
    return 1 if missed or invalid or failed_c or failed_p else 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    finally:
        shutil.rmtree(WORK, ignore_errors=True)
