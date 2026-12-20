// `core.stash` / `core.unstash` installed-CLI canary (Tier B #1).
pipeline {
    stages {
        stage("build") {
            sh("mkdir -p src")
            writeFile(file = "src/lpr104.txt", text = "lpr104-data")
            sh("mkdir -p docs")
            writeFile(file = "docs/readme.md", text = "lpr104-readme")
            // Stash only the src/ tree — the excludes filter drops docs/readme.md
            stash(name = "lpr104-files", includes = "src/**,docs/**")
        }
        stage("use") {
            // Wipe the workspace before unstash to prove the bytes come from the stash,
            sh("rm -rf src docs")
            unstash(name = "lpr104-files")
            sh("test -f src/lpr104.txt && echo SRC_OK")
            sh("test -f docs/readme.md && echo DOCS_OK")
            sh("cat src/lpr104.txt")
        }
    }
}
