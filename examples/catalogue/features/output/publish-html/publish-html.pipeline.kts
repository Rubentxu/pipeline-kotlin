// `core.publishHTML` installed-CLI canary.
pipeline {
    stages {
        stage("build") {
            sh("mkdir -p reports/lpr090")
            writeFile(file = "reports/lpr090/index.html", text = "<html><body>Hello LPR-090</body></html>")
            writeFile(file = "reports/lpr090/data.html", text = "<html><body>Data</body></html>")
            publishHTML(
                name = "lpr090-html",
                reportDir = "reports/lpr090",
                reportFiles = "**/*.html",
            )
            // `publishHTML` returning normally is not the guarantee; the two
            sh("test -s reports/lpr090/index.html && test -s reports/lpr090/data.html")
        }
    }
}
