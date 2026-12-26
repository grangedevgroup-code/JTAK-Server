package org.jtak.install;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.jtak.util.Proc;

/** The computer that is installed on, with its system files below one root folder and its programs. */
class Computer {
    // Where programs are when the environment does not say it.
    private static final String DEFAULT_PATH = "/usr/sbin:/usr/bin:/sbin:/bin";
    private final Path root;
    private final String searchPath;

    Computer() {
        this(Path.of("/"), Installer.orElse(System.getenv("PATH"), DEFAULT_PATH));
    }

    Computer(Path root, String searchPath) {
        this.root = root;
        this.searchPath = searchPath;
    }

    /** The place of a system file such as /etc/passwd. */
    Path at(String path) {
        return root.resolve(path.substring(1));
    }

    boolean exists(String path) {
        return Files.exists(at(path));
    }

    /** Whether a program is installed. */
    boolean have(String program) {
        for (String folder : searchPath.split(File.pathSeparator)) {
            if (Files.isExecutable(Path.of(folder, program)) || Files.isExecutable(Path.of(folder, program + ".exe"))) {
                return true;
            }
        }
        return false;
    }

    /** Runs a program to its end, or until the time is over. */
    Proc.Result run(long timeoutSeconds, String... command) throws IOException, InterruptedException {
        return Proc.run(timeoutSeconds, command);
    }
}
