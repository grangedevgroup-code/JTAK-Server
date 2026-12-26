package org.jtak.install;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jtak.util.Proc;

/** A computer in a folder, whose programs only note how they are called. */
final class MadeUpComputer extends Computer {
    final Path root;
    final Set<String> programs = new java.util.HashSet<>();
    final Map<String, String> answers = new HashMap<>();
    final Set<String> failing = new java.util.HashSet<>();
    final List<String> calls = new ArrayList<>();

    MadeUpComputer(Path root) {
        super(root, "");
        this.root = root;
    }

    MadeUpComputer with(String... names) {
        programs.addAll(List.of(names));
        return this;
    }

    MadeUpComputer answers(String command, String output) {
        answers.put(command, output);
        return this;
    }

    MadeUpComputer file(String path, String text) throws IOException {
        Files.createDirectories(at(path).getParent());
        Files.writeString(at(path), text);
        return this;
    }

    MadeUpComputer folder(String path) throws IOException {
        Files.createDirectories(at(path));
        return this;
    }

    String text(String path) throws IOException {
        return Files.readString(at(path));
    }

    @Override
    boolean have(String program) {
        return programs.contains(program);
    }

    // Links and folders are changed as the real programs would, but only below the root folder.
    @Override
    Proc.Result run(long timeoutSeconds, String... command) throws IOException {
        String call = String.join(" ", command).replace(root.toString(), "");
        calls.add(call);
        if (command[0].equals("ln")) {
            Path link = Path.of(command[3]);
            Files.deleteIfExists(link);
            Files.createDirectories(link.getParent());
            Files.createSymbolicLink(link, Path.of(command[2].startsWith(root.toString()) ? command[2] : at(command[2]).toString()));
        } else if (command[0].equals("rm")) {
            delete(Path.of(command[2]));
        }
        return new Proc.Result(failing.contains(call) ? 1 : 0, answers.getOrDefault(call, ""));
    }

    private void delete(Path folder) throws IOException {
        if (!folder.startsWith(root)) {
            throw new IOException("refusing to delete " + folder);
        }
        try (Stream<Path> all = Files.walk(folder)) {
            for (Path p : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }

    /** Every file and link, as absolute paths of this computer. */
    Set<String> files() throws IOException {
        try (Stream<Path> all = Files.walk(root)) {
            return all.filter(p -> !Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)).map(p -> "/" + root.relativize(p))
                    .collect(Collectors.toCollection(java.util.TreeSet::new));
        }
    }

    /** The calls since the last time, without questions that change nothing. */
    List<String> changes() {
        List<String> all = calls.stream().filter(c -> !answers.containsKey(c) && !c.startsWith("cat ") && !c.startsWith("id ")).toList();
        calls.clear();
        return all;
    }
}
