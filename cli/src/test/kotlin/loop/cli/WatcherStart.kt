package loop.cli

/** The start of a watcher: a process a test's agent or check leaves running, which must outlive the start that made it. */
internal object WatcherStart {
    /** The most the start of a watcher waits for its pid file ([LEAVE]), below the 60 seconds each caller gives the start. */
    const val PID_FILE_SECONDS = 30

    /**
     * The perl a watcher's script runs first, once it read `$pidFile`: what follows runs in a process out of the reach of
     * Loop's clean up, which has written its pid there. The first process stays until that file exists, so the clean up,
     * which starts at its end, never meets a watcher half way. `ProcessGroupLauncher` ends the process group, a child not
     * yet at its `setsid` included, and each descendant a snapshot saw, wherever it is by then; `SessionProcess.stop`, the
     * end of a check, ends the group and the descendants it sees then. So the child leaves the descendants first, its
     * parent gone, then the group, then forks the watcher, which was never in either (as `DETACH` of AgySeatbeltTest,
     * Loop-275). A step that fails says so on stderr. It holds single quotes: quote it for a shell.
     */
    val LEAVE =
        "my \$middle = fork // die \"fork: \$!\\n\";\n" +
            "if (\$middle) {\n" +
            "  waitpid(\$middle, 0); die \"the middle process failed\\n\" if \$?;\n" +
            "  my \$until = time + $PID_FILE_SECONDS;\n" +
            "  until (-e \$pidFile) {\n" +
            "    die \"the watcher wrote no pid file\\n\" if time > \$until;\n" +
            "    select(undef, undef, undef, 0.01);\n" +
            "  }\n" +
            "  exit;\n" +
            "}\n" +
            "my \$parent = \$\$;\n" +
            "my \$child = fork // die \"fork: \$!\\n\"; POSIX::_exit(0) if \$child;\n" +
            "select(undef, undef, undef, 0.01) while getppid() == \$parent;\n" +
            "POSIX::setsid() > 0 or die \"setsid: \$!\\n\";\n" +
            "my \$watcher = fork // die \"fork: \$!\\n\"; POSIX::_exit(0) if \$watcher;\n" +
            "open(my \$f, '>', \"\$pidFile.tmp\") or die \"open: \$!\\n\";\n" +
            "print \$f \"\$\$\\n\"; close(\$f) or die \"close: \$!\\n\";\n" +
            "open(STDIN, '<', '/dev/null'); open(STDOUT, '>', '/dev/null');\n" +
            "rename(\"\$pidFile.tmp\", \$pidFile) or die \"rename: \$!\\n\"; open(STDERR, '>', '/dev/null');\n"
}
