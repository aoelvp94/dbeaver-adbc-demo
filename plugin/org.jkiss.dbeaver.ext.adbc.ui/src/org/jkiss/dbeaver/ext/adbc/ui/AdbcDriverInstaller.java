/*
 * DBeaver - Universal Database Manager
 * Copyright (C) 2010-2026 DBeaver Corp and others
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jkiss.dbeaver.ext.adbc.ui;

import org.jkiss.code.NotNull;
import org.jkiss.code.Nullable;
import org.jkiss.dbeaver.DBException;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;
import org.jkiss.dbeaver.runtime.DBWorkbench;
import org.jkiss.dbeaver.ui.ShellUtils;
import org.jkiss.dbeaver.ui.UIUtils;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Installs ADBC drivers with <a href="https://docs.columnar.tech/dbc/">dbc</a>, which must be on the computer.
 */
final class AdbcDriverInstaller {

    private static final String TITLE = "Install ADBC driver";
    private static final String DBC_PAGE = "https://docs.columnar.tech/dbc/getting_started/installation/";
    // Starts with a letter, so that it is never an option of dbc
    private static final Pattern DRIVER_NAME = Pattern.compile("[A-Za-z][\\w-]*");
    private static final Pattern DETAILS = Pattern.compile("^(?:Version|Title|License): .+$", Pattern.MULTILINE);

    private AdbcDriverInstaller() {
    }

    static boolean isDriverName(@NotNull String driver) {
        return DRIVER_NAME.matcher(driver).matches();
    }

    /** Shows what dbc would install, and installs it if the user agrees. */
    static void install(@NotNull String driver) {
        String dbc = findProgram();
        if (dbc == null) {
            if (DBWorkbench.getPlatformUI().confirmAction(
                TITLE, "This needs dbc, the ADBC driver manager, which is not on this computer. Open the page that says how to install it?")) {
                ShellUtils.launchProgram(DBC_PAGE);
            }
            return;
        }
        try {
            String info = run("Look for ADBC driver " + driver, dbc, "info", driver);
            StringBuilder details = new StringBuilder();
            for (Matcher matcher = DETAILS.matcher(info); matcher.find(); ) {
                details.append(matcher.group()).append('\n');
            }
            if (!DBWorkbench.getPlatformUI().confirmAction(
                TITLE, details + "\nDownload and install this driver for your user, with \"dbc install " + driver + "\"?")) {
                return;
            }
            run("Install ADBC driver " + driver, dbc, "install", driver);
            DBWorkbench.getPlatformUI().showMessageBox(TITLE, "The driver '" + driver + "' is installed.", false);
        } catch (InvocationTargetException e) {
            DBWorkbench.getPlatformUI().showError(TITLE, "Cannot install the driver '" + driver + "'", e.getTargetException());
        } catch (InterruptedException e) {
            // cancelled by the user
        }
    }

    /** An application that starts from the desktop often has a shorter PATH than the terminal. */
    @Nullable
    private static String findProgram() {
        boolean windows = System.getProperty("os.name").startsWith("Windows");
        List<Path> folders = new ArrayList<>();
        String path = System.getenv("PATH");
        if (path != null) {
            for (String folder : path.split(Pattern.quote(System.getProperty("path.separator")))) {
                try {
                    if (!folder.isBlank() && Path.of(folder).isAbsolute()) {
                        folders.add(Path.of(folder));
                    }
                } catch (IllegalArgumentException e) {
                    // not a path
                }
            }
        }
        folders.add(Path.of(System.getProperty("user.home"), ".local", "bin"));
        if (!windows) {
            folders.add(Path.of("/opt/homebrew/bin"));
            folders.add(Path.of("/usr/local/bin"));
        }
        for (Path folder : folders) {
            Path file = folder.resolve(windows ? "dbc.exe" : "dbc");
            if (Files.isRegularFile(file) && Files.isExecutable(file)) {
                return file.toString();
            }
        }
        return null;
    }

    @NotNull
    private static String run(@NotNull String task, @NotNull String... command) throws InvocationTargetException, InterruptedException {
        String[] output = new String[1];
        UIUtils.runInProgressService(monitor -> {
            monitor.beginTask(task, 1);
            try {
                output[0] = run(monitor, command);
            } catch (IOException | DBException e) {
                throw new InvocationTargetException(e);
            } finally {
                monitor.done();
            }
        });
        return output[0];
    }

    @NotNull
    private static String run(@NotNull DBRProgressMonitor monitor, @NotNull String... command)
        throws IOException, DBException, InterruptedException {
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        try {
            process.getOutputStream().close(); // it must not wait for an answer
            CompletableFuture<String> output = CompletableFuture.supplyAsync(() -> {
                try {
                    return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                } catch (IOException e) {
                    return "";
                }
            });
            while (!process.waitFor(200, TimeUnit.MILLISECONDS)) {
                if (monitor.isCanceled()) {
                    throw new InterruptedException();
                }
            }
            String text = output.join().replaceAll("\u001B\\[[\\d;?]*[A-Za-z]", "").trim();
            if (process.exitValue() != 0) {
                throw new DBException(text.isEmpty() ? "dbc ended with code " + process.exitValue() : text);
            }
            return text;
        } finally {
            process.destroy();
        }
    }
}
