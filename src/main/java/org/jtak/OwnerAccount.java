package org.jtak;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jtak.install.Installer;
import org.jtak.util.Json;
import org.jtak.util.Proc;

/** Carries out root's commands as the account that owns the data folder, so that root follows no link of that account and leaves no file it cannot open. */
final class OwnerAccount {
    /** The command that carries out one request from its input and prints the answer as its last line. */
    static final String ANSWER = "answer";
    private static final Logger LOG = Logger.getLogger(OwnerAccount.class.getName());
    private static final String ROOT = "root";
    private static final int CHOWN_SECONDS = 60;

    private OwnerAccount() {
    }

    /** What an administrator asked for on the command line. */
    record Request(String command, List<String> rest, Map<String, String> opts, List<String> flags) {
        private String toJson() {
            return Json.write(Json.map("command", command, "rest", rest, "opts", opts, "flags", flags));
        }

        private static Request fromJson(String text) {
            Map<String, Object> from = Json.parseObject(text);
            Map<String, String> opts = new LinkedHashMap<>();
            Json.obj(from, "opts").forEach((name, value) -> opts.put(name, String.valueOf(value)));
            return new Request(Json.str(from, "command", ""), Json.strings(from, "rest"), opts, Json.strings(from, "flags"));
        }
    }

    /** The other account that owns the data folder when this process is root, or nothing when root itself runs the server. */
    static Optional<String> of(Path data) throws IOException {
        if (Installer.os().equals("windows") || !Proc.isAdministrator() || !Files.isDirectory(data)) {
            return Optional.empty();
        }
        String owner = Files.getOwner(data).getName();
        boolean hasAccount = !owner.chars().allMatch(Character::isDigit);
        return !hasAccount || owner.equals(ROOT) || isUsedByRoot(data, owner) ? Optional.empty() : Optional.of(owner);
    }

    // The installer's account never shares its folder with root, and could rename a file of root to make it look so.
    private static boolean isUsedByRoot(Path data, String owner) throws IOException {
        Path settings = data.resolve("config.json");
        return !owner.equals(Installer.ACCOUNT) && Files.isRegularFile(settings, LinkOption.NOFOLLOW_LINKS)
                && ROOT.equals(Files.getOwner(settings, LinkOption.NOFOLLOW_LINKS).getName());
    }

    /** Gives a folder an administrator filled to the account that owns the data folder. */
    static void shareFolder(Path data, Path folder) throws IOException, InterruptedException {
        Optional<String> owner = of(data);
        if (owner.isEmpty() || !Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Proc.Result done = Proc.run(CHOWN_SECONDS, "chown", "-hR", owner.get(), folder.toString());
        if (!done.ok()) {
            throw new IOException("could not make " + owner.get() + " the owner of " + folder + ": " + done.output().strip());
        }
    }

    /** Carries out a request in a new process of the owner and returns its answer. */
    static AdminCommands.Result run(String owner, Path data, Request request) throws IOException, InterruptedException {
        String line = String.join(" ", program(data).stream().map(Installer::quote).toList());
        return ask(asOwner(Installer.os(), owner, line), request);
    }

    // The command line that starts this program again from any folder to answer one request.
    static List<String> program(Path data) {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString()));
        if (System.getProperty("jtak.home") != null) {
            command.add("-Djtak.home=" + fullPath(System.getProperty("jtak.home")));
        }
        String classPath = Stream.of(System.getProperty("java.class.path").split(File.pathSeparator)).map(OwnerAccount::fullPath)
                .collect(Collectors.joining(File.pathSeparator));
        command.addAll(List.of("-cp", classPath, Main.class.getName(), ANSWER, "--data", data.toString()));
        return command;
    }

    private static String fullPath(String path) {
        return Path.of(path).toAbsolutePath().toString();
    }

    /** The ways to run a shell line as another account that has no shell of its own, best one first. */
    static List<List<String>> asOwner(String os, String owner, String line) {
        boolean namesShell = os.equals("linux") || os.equals("openbsd");
        List<String> su = namesShell ? List.of("su", "-s", "/bin/sh", owner, "-c", line) : List.of("su", "-m", owner, "-c", line);
        List<String> chpst = List.of("chpst", "-u", owner, "/bin/sh", "-c", line);
        // A small Linux system may come without su, but not without chroot.
        List<String> chroot = List.of("chroot", "--userspec=" + owner, "/", "/bin/sh", "-c", line);
        return os.equals("linux") ? List.of(su, chpst, chroot) : List.of(su, chpst);
    }

    /** Hands a request to the first of these programs that exists and returns the answer it prints. */
    static AdminCommands.Result ask(List<List<String>> ways, Request request) throws IOException, InterruptedException {
        Process child = start(ways);
        try (OutputStream in = child.getOutputStream()) {
            in.write(request.toJson().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            LOG.log(Level.FINE, "the process ended before it read the request, and what it printed says why", e);
        }
        String printed = new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8).stripTrailing();
        int code = child.waitFor();
        int lastLine = printed.lastIndexOf('\n') + 1;
        System.out.print(printed.substring(0, lastLine));
        if (code != 0 || printed.isEmpty()) {
            throw new IOException("the command could not be carried out as the owner of the data folder: " + printed.substring(lastLine));
        }
        return AdminRequests.fromJson(Json.parseObject(printed.substring(lastLine)));
    }

    private static Process start(List<List<String>> ways) throws IOException {
        IOException missing = new IOException("root needs the program " + ways.getFirst().getFirst() + " to work on a data folder of another account");
        for (List<String> way : ways) {
            try {
                return new ProcessBuilder(way).directory(Path.of("/").toFile()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
            } catch (IOException e) {
                LOG.log(Level.FINE, "could not start " + way.getFirst(), e);
                missing.addSuppressed(e);
            }
        }
        throw missing;
    }

    /** Carries out the request that arrives as input and prints the answer as one line. */
    static int answer(Path data) throws Exception {
        Request request = Request.fromJson(new String(System.in.readAllBytes(), StandardCharsets.UTF_8));
        AdminCommands.Result result = Main.adminResult(data, request.command(), request.rest(), request.opts(), request.flags());
        System.out.println(Json.write(AdminRequests.toJson(result)));
        return 0;
    }
}
