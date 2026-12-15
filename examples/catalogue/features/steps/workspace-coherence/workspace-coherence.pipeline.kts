
// The four workspace-aware Steps must agree on ONE base: the effective working
pipeline {
    stages {
        stage("coherence") {
            // At the STAGE workspace root. If any Step inside the scope resolved
            writeFile(file = "at-root.txt", text = "ROOT")
            // The root's own `victim`, created with `sh` so it exists whatever the
            sh("mkdir -p victim && echo KEEP-ROOT > victim/keep.txt")

            dir("inner") {
                // The scope's anchor, created with `sh`: the stash always has
                sh("echo INNER > anchor.txt")
                // The scope's `victim`, also created with `sh`: the scope's own
                sh("mkdir -p victim && echo KEEP-SCOPE > victim/keep.txt")

                // The file Step's own target, under its own name so that it is
                writeFile(file = "written.txt", text = "WRITTEN")
                sh("test -f written.txt && echo WROTE_HERE || echo LEG_write_scope")

                // The stash must see the SCOPE, not the stage workspace: it has to
                stash(name = "coherence", includes = "*.txt")
                sh("rm -f anchor.txt")
                unstash(name = "coherence")
                sh("test -f anchor.txt && echo RESTORED || echo LEG_restore_scope")

                // The stash must not have carried the stage root's file INTO the
                sh("test ! -e at-root.txt && echo SCOPE_CLEAN || echo LEG_root_leaked")

                // The delete must hit the scope's own subdirectory.
                deleteDir("victim")
                sh("test ! -f victim/keep.txt && echo VICTIM_GONE || echo LEG_delete_scope")
            }

            // The scope's Steps never reached the stage root's own files.
            sh("test -f at-root.txt && echo ROOT_SURVIVED || echo LEG_root_lost")
            sh("test -f victim/keep.txt && echo ROOT_VICTIM_SURVIVED || echo LEG_root_victim_lost")
            // And the scope's file did not end up ABOVE the scope.
            sh("test ! -f anchor.txt && echo ROOT_NOT_POLLUTED || echo LEG_restore_escaped")
        }
    }
}
