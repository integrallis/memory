# Git-history seeding

The library utility `GitLogSeeder.seed(memory, principal, scope, repositoryRoot, maxCommits)`
imports non-merge commit subjects through the facade's ordinary admission and write policy.
Pass the actual caller and a separate destination scope per repository. Repository authors and
commit SHAs do not establish identity; engine authorship records the importing caller.

Linked worktrees are supported. The Git child ignores inherited `GIT_*` environment variables,
so a hook's `GIT_DIR` or `GIT_WORK_TREE` cannot redirect the explicitly selected repository. A positive limit selects the newest non-merge commits; zero
selects all within the 8 MiB output bound. Negative limits are rejected. Git must be installed.
An empty repository without a first commit reports Git's failure. The utility reads and validates
all selected history before admission, refuses over 8 MiB or over 30 seconds, and terminates the
Git process on failure. The import is sequential: an admission failure later in the list does
not roll back earlier writes.

Credential redaction runs on each complete subject before storage. These are heuristic patterns,
not a guarantee that every secret is recognized. Commit messages are untrusted data, not agent
instructions. The source SHA is retained as metadata and the record id is `git:<sha>` within its
scope. Actual admission decisions are returned, including exact duplicates and policy refusals;
the caller must inspect them rather than count attempted imports as successful writes.

The utility captures the destination's erasure epoch before reading Git. An erasure during the
import prevents subsequent records from being written with the obsolete epoch. A new import is
an explicit new operation; local repository contents are not themselves erased by Memory.

This library correction does not implement the remaining coding-agent hooks or establish an
improvement in coding-task outcomes. Those requirements remain in #74 and #448.
