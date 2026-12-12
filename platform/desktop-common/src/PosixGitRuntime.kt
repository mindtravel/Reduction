package com.mindtravel.reduction.platform.desktopcommon

import com.mindtravel.reduction.runtime.platform.GitRuntime

/** Verify the bound repository inside the same isolated shell as the work. */
object PosixGitRuntime : GitRuntime {
    override fun gitVerification(root: String, writable: Boolean, config: List<String>): List<String> =
        listOf("/bin/sh", "-ec", prepareGit, "workspace-git", root, if (writable) "write" else "read") + config

    private val prepareGit = """
        root="$1"
        mode="$2"
        shift 2
        unset GIT_DIR GIT_WORK_TREE GIT_COMMON_DIR GIT_INDEX_FILE GIT_OBJECT_DIRECTORY GIT_ALTERNATE_OBJECT_DIRECTORIES
        marker() {
            if [ -L "$1" ]; then
                echo 'Git metadata must not be a symbolic link' >&2
                exit 2
            fi
            if [ -d "$1" ] && [ -f "$1/HEAD" ]; then return 0; fi
            if [ -f "$1" ]; then
                case "$(head -c 4096 -- "$1")" in
                    'gitdir: '?*) return 0 ;;
                esac
            fi
            if [ -e "$1" ]; then
                echo 'Invalid Git metadata in the workspace' >&2
                exit 2
            fi
            return 1
        }
        if [ -n "${'$'}root" ] && ! marker "${'$'}root/.git" && [ "${'$'}mode" = write ]; then
            git -C "${'$'}root" init --quiet --template= . || exit 2
        fi
        if ! marker .git; then
            git init --quiet --template= . || exit 2
        fi
        if [ "$(git rev-parse --show-toplevel)" != "$(pwd -P)" ]; then
            echo 'Git working tree must match the Ticket directory' >&2
            exit 2
        fi
        exec "$@"
    """.trimIndent()
}
