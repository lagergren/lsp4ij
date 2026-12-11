/*******************************************************************************
 * Copyright (c) 2025 Red Hat, Inc.
 * Distributed under license by Red Hat, Inc. All rights reserved.
 * This file is made available under the terms of the
 * Eclipse Public License v2.0 which accompanies this distribution,
 * and is available at http://www.eclipse.org/legal/epl-v20.html
 *
 * Contributors:
 * Red Hat, Inc. - initial API and implementation
 ******************************************************************************/
package com.redhat.devtools.lsp4ij.dap.configurations;

import com.intellij.execution.util.ProgramParametersUtil;
import com.intellij.lang.Language;
import com.intellij.openapi.components.StoredProperty;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.io.FileUtil;
import com.intellij.openapi.util.io.OSAgnosticPathUtil;
import com.intellij.openapi.vfs.VirtualFile;
import com.redhat.devtools.lsp4ij.LSPIJUtils;
import com.redhat.devtools.lsp4ij.dap.DAPBundle;
import com.redhat.devtools.lsp4ij.dap.DebugAdapterManager;
import com.redhat.devtools.lsp4ij.dap.DebugMode;
import com.redhat.devtools.lsp4ij.dap.DebugServerWaitStrategy;
import com.redhat.devtools.lsp4ij.dap.LaunchConfiguration;
import com.redhat.devtools.lsp4ij.dap.configurations.extractors.NetworkAddressExtractor;
import com.redhat.devtools.lsp4ij.dap.configurations.options.AttachConfigurable;
import com.redhat.devtools.lsp4ij.dap.configurations.options.FileOptionConfigurable;
import com.redhat.devtools.lsp4ij.dap.configurations.options.WorkingDirectoryConfigurable;
import com.redhat.devtools.lsp4ij.dap.definitions.DebugAdapterServerDefinition;
import com.redhat.devtools.lsp4ij.dap.definitions.userdefined.UserDefinedDebugAdapterServerDefinition;
import com.redhat.devtools.lsp4ij.installation.CommandLineUpdater;
import com.redhat.devtools.lsp4ij.internal.StringUtils;
import com.redhat.devtools.lsp4ij.templates.ServerMappingSettings;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.annotations.TestOnly;
import org.jetbrains.jps.model.fileTypes.FileNameMatcherFactory;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

import static com.redhat.devtools.lsp4ij.dap.descriptors.DebugAdapterDescriptorFactory.DEFAULT_LAUNCH_CONFIGURATIONS;

/**
 * Debug Adapter Protocol (DAP) run configuration options.
 * <p>
 * A run configuration refers to a debug adapter of the settings, or of a plugin, by its id ({@link #getServerId()}),
 * and to a debug configuration of that debug adapter, of its debug mode, by its id
 * ({@link #getDebugConfigurationId()}). What belongs to the debug adapter, as its command or its mappings, comes from
 * the debug adapter as it is when it is read, unless the run configuration has its own value, which overrides it: a
 * plugin sets one, as its presets do, or a run configuration of an older LSP4IJ, which copied the debug adapter when it
 * was created, has one (#2556). The stored options keep their names, so that a run configuration of an older LSP4IJ,
 * and a plugin which reads or writes them, keep working.
 * <p>
 * The debug configuration and the run configuration's own DAP parameters are stored once, for its debug mode, as a
 * language server stores one command (#2559): under the names of a launch, {@code launchConfigurationId} and
 * {@code launchConfiguration}, in the Launch debug mode, and of an attach, {@code attachConfigurationId} and
 * {@code attachConfiguration}, in the Attach debug mode. A run configuration of an earlier LSP4IJ stored both: it keeps
 * those of its debug mode, and the run uses only these, as it did. The others are dropped when the migration converts
 * it, or when its editor changes its debug mode or its debug adapter
 * ({@link #keepDebugConfigurationOfDebugModeOnly()}).
 */
public class DAPRunConfigurationOptions extends DAPRunConfigurationOptionsBase implements FileOptionConfigurable, WorkingDirectoryConfigurable, AttachConfigurable, DebuggableFile, CommandLineUpdater {

    /**
     * A setting of the debug adapter which a run configuration can override with its own value, and which the editor
     * of a run configuration doesn't edit: only a plugin, or an older LSP4IJ which copied the debug adapter, sets it.
     * The DAP parameters, and the address and the port of an attach, which a run configuration can override too, are
     * edited in its editor, and aren't among them.
     */
    @ApiStatus.Internal
    public enum DebugAdapterField {
        COMMAND,
        /**
         * The environment variables, which {@link DAPRunConfiguration} stores, and not the options.
         */
        ENVIRONMENT_VARIABLES,
        /**
         * The debug server wait strategy, with its connect timeout and its debug server ready pattern, which override
         * the debug adapter together.
         */
        DEBUG_SERVER_WAIT,
        SERVER_MAPPINGS,
        SERVER_NAME,
        SERVER_URL,
        INSTALLER_CONFIGURATION
    }

    /**
     * How the client waits for the debug adapter to be ready: a {@link DebugServerWaitStrategy#TIMEOUT} with its connect
     * timeout, or a {@link DebugServerWaitStrategy#TRACE} with its debug server ready pattern. The own wait of a run
     * configuration is the three values as they are stored, which may have a value which its strategy doesn't use, as
     * the editor of an older LSP4IJ stored all three: {@link #inEffect()} gives what the run uses of them.
     *
     * @param strategy       the strategy.
     * @param connectTimeout the connect timeout in milliseconds, or 0.
     * @param readyPattern   the debug server ready pattern, or an empty string.
     */
    @ApiStatus.Internal
    public record DebugServerWait(@NotNull DebugServerWaitStrategy strategy, int connectTimeout,
                                  @NotNull String readyPattern) {

        /**
         * No connect timeout and no ready pattern, as the options store when the run configuration has no own value.
         */
        public static final DebugServerWait NONE = new DebugServerWait(DebugServerWaitStrategy.TIMEOUT, 0, "");

        /**
         * Returns how the client waits for a user-defined debug adapter, which stores a connect timeout and a debug
         * server ready pattern without a strategy: the connect timeout if it has one, else the pattern if it has one
         * (see {@link UserDefinedDebugAdapterServerDefinition#getDebugServerWaitStrategy()}).
         *
         * @param connectTimeout the connect timeout of the debug adapter, or 0.
         * @param readyPattern   the debug server ready pattern of the debug adapter, or null.
         * @return the wait in effect.
         */
        public static @NotNull DebugServerWait ofDebugAdapter(int connectTimeout, @Nullable String readyPattern) {
            return connectTimeout <= 0 && StringUtils.isNotBlank(readyPattern)
                    ? new DebugServerWait(DebugServerWaitStrategy.TRACE, 0, readyPattern)
                    : new DebugServerWait(DebugServerWaitStrategy.TIMEOUT, Math.max(connectTimeout, 0), "");
        }

        /**
         * Returns what the run uses of this wait: the pattern only to wait for a trace, and the connect timeout
         * otherwise.
         *
         * @return the wait in effect.
         */
        public @NotNull DebugServerWait inEffect() {
            return strategy == DebugServerWaitStrategy.TRACE
                    ? new DebugServerWait(DebugServerWaitStrategy.TRACE, 0, readyPattern)
                    : new DebugServerWait(DebugServerWaitStrategy.TIMEOUT, Math.max(connectTimeout, 0), "");
        }
    }

    /**
     * The extractor of the debug server ready pattern which it was created for: the pattern in use can come from the
     * debug adapter, which can change it at any time.
     */
    private record PatternExtractor(@NotNull String pattern, @NotNull NetworkAddressExtractor extractor) {
    }

    private volatile @Nullable PatternExtractor networkAddressExtractor;

    // A setting whose getter gives the value of the debug adapter when the run configuration has none of its own has
    // a default which means none: null for a text, which a blank value is stored as, an empty list for the mappings,
    // and TIMEOUT and 0 for the wait. The serializer of the options writes each value which isn't the default through
    // its getter: an own value, the only one which isn't the default, is then written as it is stored, and the value of
    // the debug adapter never is. A value which a getter gives must never be set back as an own value: it would then be
    // written, and the run configuration would keep it when its debug adapter changes (#2556).

    // Configuration settings
    private final StoredProperty<String> file = string("")
            .provideDelegate(this, "file");

    private final StoredProperty<String> workingDirectory = string("")
            .provideDelegate(this, "workingDirectory");

    private final StoredProperty<String> debugMode = string(DebugMode.LAUNCH.name())
            .provideDelegate(this, "debugMode");

    // The debug configuration of the debug mode, and the own DAP parameters of the run configuration, are stored
    // under the names of their debug mode, which a plugin sets in whatever order it sets the debug mode (#2559). An id
    // without a value is stored as none, which is the default, as for the DAP parameters, so that the one of the debug
    // mode which isn't used any more is dropped without being written
    private final StoredProperty<String> launchConfigurationId = string(null)
            .provideDelegate(this, "launchConfigurationId");

    private final StoredProperty<String> launchConfiguration = string(null)
            .provideDelegate(this, "launchConfiguration");

    private final StoredProperty<String> attachConfigurationId = string(null)
            .provideDelegate(this, "attachConfigurationId");

    private final StoredProperty<String> attachConfiguration = string(null)
            .provideDelegate(this, "attachConfiguration");

    // Mappings settings
    private final StoredProperty<List<ServerMappingSettings>> serverMappings = this.<ServerMappingSettings>list()
            .provideDelegate(this, "serverMappings");

    // Server settings
    private final StoredProperty<String> serverId = string("")
            .provideDelegate(this, "serverId");

    private final StoredProperty<String> serverName = string(null)
            .provideDelegate(this, "serverName");

    // The name of the debug adapter when the run configuration was made to refer to it, which names it when it isn't
    // found: not an own value, which would override its name
    private final StoredProperty<String> lastKnownServerName = string(null)
            .provideDelegate(this, "lastKnownServerName");

    private final StoredProperty<String> serverUrl = string(null)
            .provideDelegate(this, "serverUrl");

    private final StoredProperty<String> command = string(null)
            .provideDelegate(this, "command");

    private final StoredProperty<String> debugServerWaitStrategy = string(DebugServerWaitStrategy.TIMEOUT.name())
            .provideDelegate(this, "debugServerWaitStrategy");

    private final StoredProperty<Integer> connectTimeout = property(0)
            .provideDelegate(this, "connectTimeout");

    private final StoredProperty<String> debugServerReadyPattern = string(null)
            .provideDelegate(this, "debugServerReadyPattern");

    private final StoredProperty<String> attachAddress = string(null)
            .provideDelegate(this, "attachAddress");

    private final StoredProperty<String> attachPort = string(null)
            .provideDelegate(this, "attachPort");

    private final StoredProperty<Boolean> attachStartServer = property(false)
            .provideDelegate(this, "attachStartServer");

    // Installer settings
    private final StoredProperty<String> installerConfiguration = string(null)
            .provideDelegate(this, "installerConfiguration");

    // An LSP4IJ before 0.31.0 stored the run configuration with a copy of its debug adapter, and with the debug
    // configurations of both debug modes
    private static final int COPIES_DEBUG_ADAPTER = 0;

    // A development build of 0.31.0 stored the run configuration (#2598): it refers to its debug adapter, and may have
    // the debug configurations of both debug modes
    private static final int REFERS_TO_DEBUG_ADAPTER = 1;

    // The run configuration refers to its debug adapter, and has the debug configuration of its debug mode only (#2559)
    private static final int STORES_ONE_DEBUG_CONFIGURATION = 2;

    // STORES_ONE_DEBUG_CONFIGURATION once the own values of the run configuration override those of its debug adapter:
    // in a new run configuration, and in one which the migration examined. An older LSP4IJ, which stored a copy of the
    // debug adapter, stored none, and the platform reads stored options into new ones, so that it reads as
    // COPIES_DEBUG_ADAPTER
    private final StoredProperty<Integer> format = property(COPIES_DEBUG_ADAPTER)
            .provideDelegate(this, "format");

    // Configuration settings

    @Override
    @Nullable
    public String getWorkingDirectory() {
        return workingDirectory.getValue(this);
    }

    @Override
    public void setWorkingDirectory(@Nullable String workingDirectory) {
        this.workingDirectory.setValue(this, workingDirectory);
    }

    @Override
    @Nullable
    public String getFile() {
        return file.getValue(this);
    }

    @Override
    public void setFile(@Nullable String file) {
        this.file.setValue(this, file);
    }

    /**
     * Returns the working directory to run with: {@link #getWorkingDirectory()} with IntelliJ's macros expanded, as
     * {@code $PROJECT_DIR$}, as for the command, a leading {@code ~} expanded to the user's home directory, and a
     * relative path resolved against the project's directory. An absolute path, or one which starts with a separator,
     * stays as it is. {@link #getWorkingDirectory()} keeps the text as it is stored, which the settings editor shows.
     *
     * @param project the project, whose directory a relative path is resolved against, and whose macros are expanded,
     *                or null if it isn't known: a relative path and a macro then stay as they are.
     * @return the working directory to run with, or null or blank if none is set.
     */
    public @Nullable String getResolvedWorkingDirectory(@Nullable Project project) {
        return resolvePath(expandMacros(getWorkingDirectory(), project), project != null ? project.getBasePath() : null);
    }

    /**
     * Returns the file to run with: {@link #getFile()} with a leading {@code ~} expanded to the user's home directory,
     * and a relative path resolved against the working directory to run with
     * ({@link #getResolvedWorkingDirectory(Project)}) when one is set, as the Debug Adapter, which runs in it, resolves
     * the path, and otherwise against the project's directory. An absolute path, or one which starts with a
     * separator, stays as it is. {@link #getFile()} keeps the text as it is stored, which the settings editor shows.
     *
     * @param project the project, whose directory a relative working directory, or without a working directory a
     *                relative path, is resolved against, or null if it isn't known: a relative path then stays as it
     *                is without a working directory, and relative to a relative working directory.
     * @return the file to run with, or null or blank if none is set.
     */
    public @Nullable String getResolvedFile(@Nullable Project project) {
        String projectDirectory = project != null ? project.getBasePath() : null;
        return resolvePath(getFile(), getFileDirectory(expandMacros(getWorkingDirectory(), project), projectDirectory));
    }

    /**
     * Returns the given path with IntelliJ's macros expanded, as {@code $PROJECT_DIR$} or {@code $USER_HOME$}, as the
     * command of a debug adapter has them (#2560).
     *
     * @param path    the path as it is stored, or null.
     * @param project the project, or null if it isn't known: the path then stays as it is.
     * @return the path with its macros expanded, or the given path if it has none.
     */
    public static @Nullable String expandMacros(@Nullable String path, @Nullable Project project) {
        if (path == null || project == null || path.indexOf('$') < 0) {
            return path;
        }
        return ProgramParametersUtil.expandPathAndMacros(path, null, project);
    }

    /**
     * Returns the directory which a relative file is relative to: the given working directory, with a leading
     * {@code ~} expanded and a relative path resolved against the project's directory, when one is set, and otherwise
     * the project's directory.
     *
     * @param workingDirectory the working directory, with its macros expanded ({@link #expandMacros}), or null.
     * @param projectDirectory the project's directory, or null if it isn't known.
     * @return the directory which a relative file is relative to, or null if there is none.
     */
    public static @Nullable String getFileDirectory(@Nullable String workingDirectory,
                                                    @Nullable String projectDirectory) {
        String resolvedWorkingDirectory = resolvePath(workingDirectory, projectDirectory);
        return StringUtils.isNotBlank(resolvedWorkingDirectory) ? resolvedWorkingDirectory : projectDirectory;
    }

    /**
     * Returns the given path to run with: an absolute path as it is, and otherwise a leading {@code ~} expanded to the
     * user's home directory and a relative path resolved against the given directory, normalized. A path which starts
     * with a separator stays as it is too: on Windows, where {@code /working/directory} has no drive and so isn't
     * absolute, it names a directory from the root of the current drive, as the Debug Adapter got it before.
     *
     * @param path      the path as it is stored, or null.
     * @param directory the directory which a relative path is relative to, or null if there is none: a relative path
     *                  then stays as it is.
     * @return the path to run with, or the given one if it is null or blank, or isn't a path of this system.
     */
    public static @Nullable String resolvePath(@Nullable String path, @Nullable String directory) {
        if (path == null || StringUtils.isBlank(path) || FileUtil.isAbsolute(path)
                || path.charAt(0) == '/' || path.charAt(0) == '\\') {
            return path;
        }
        try {
            Path resolved = Path.of(expandUserHome(path));
            if (!resolved.isAbsolute()) {
                if (directory == null) {
                    return path;
                }
                resolved = Path.of(directory).resolve(resolved);
            }
            return resolved.normalize().toString();
        } catch (InvalidPathException e) {
            return path;
        }
    }

    /**
     * Returns the given path with a leading {@code ~} expanded to the user's home directory: {@code ~} alone, or
     * followed by a separator, {@code /} or {@code \}. Any other path, such as {@code ~user/file}, stays as it is. This
     * is {@code OSAgnosticPathUtil.expandUserHome}, which replaces the {@code FileUtil.expandUserHome} that IntelliJ
     * 2025.3 schedules for removal.
     *
     * @param path the path.
     * @return the path with a leading {@code ~} expanded, or the given path.
     */
    static @NotNull String expandUserHome(@NotNull String path) {
        return OSAgnosticPathUtil.expandUserHome(path);
    }

    public DebugMode getDebugMode() {
        return DebugMode.get(debugMode.getValue(this));
    }

    public void setDebugMode(DebugMode debugMode) {
        this.debugMode.setValue(this, debugMode.name());
    }

    /**
     * Returns the id of the debug configuration of its debug adapter which the run configuration refers to, of its
     * debug mode ({@link #getDebugMode()}), as it stores one (#2559). Its DAP parameters are those which the run sends,
     * unless the run configuration has its own ones ({@link #getDapParameters()}).
     *
     * @return the id, or an empty string for the first debug configuration of the debug mode.
     */
    public @NotNull String getDebugConfigurationId() {
        return getDebugConfigurationId(getDebugMode());
    }

    /**
     * Sets the id of the debug configuration of its debug adapter which the run configuration refers to, of its debug
     * mode ({@link #getDebugMode()}): set the debug mode first.
     *
     * @param debugConfigurationId the id, or a blank one for the first debug configuration of the debug mode.
     */
    public void setDebugConfigurationId(@Nullable String debugConfigurationId) {
        getDebugConfigurationIdProperty(getDebugMode()).setValue(this, ownValue(debugConfigurationId));
    }

    /**
     * Returns the id of the debug configuration of the given debug mode which the run configuration stores: the one of
     * its debug mode, or the one of the other debug mode, which a run configuration of an earlier LSP4IJ stored too.
     *
     * @param debugMode the debug mode.
     * @return the id, or an empty string if it stores none.
     */
    @ApiStatus.Internal
    public @NotNull String getDebugConfigurationId(@NotNull DebugMode debugMode) {
        return Objects.requireNonNullElse(getDebugConfigurationIdProperty(debugMode).getValue(this), "");
    }

    private @NotNull StoredProperty<String> getDebugConfigurationIdProperty(@NotNull DebugMode debugMode) {
        return debugMode == DebugMode.ATTACH ? attachConfigurationId : launchConfigurationId;
    }

    private @NotNull StoredProperty<String> getOwnDapParametersProperty(@NotNull DebugMode debugMode) {
        return debugMode == DebugMode.ATTACH ? attachConfiguration : launchConfiguration;
    }

    /**
     * Returns the DAP parameters (JSON) which the run sends, of the debug mode ({@link #getDebugMode()}): the run
     * configuration's own ones if it has some, and otherwise those of the debug configuration of its debug adapter
     * which it refers to ({@link #getDebugConfigurationId()}), as they are written, with {@code ${file}} and
     * {@code ${workspaceFolder}} not filled in: the run fills them.
     *
     * @return the DAP parameters, or an empty string if the debug configuration isn't found.
     * @implNote It gives those of the debug configuration when the run configuration has none of its own: setting what
     * it gives back with {@link #setDapParameters(String)} would make them its own copy, which a later change of the
     * debug configuration doesn't reach. It reads them through {@link #getLaunchConfiguration()} and
     * {@link #getAttachConfiguration()}, which the options of a plugin may override.
     */
    public String getDapParameters() {
        // Through the getters, which the options of a plugin may override
        return getDebugMode() == DebugMode.ATTACH ? getAttachConfiguration() : getLaunchConfiguration();
    }

    /**
     * Sets the run configuration's own DAP parameters (JSON) of its debug mode ({@link #getDebugMode()}), which
     * override those of the debug configuration which it refers to: set the debug mode first. A blank value refers to
     * them again.
     *
     * @param dapParameters the DAP parameters, or a blank value for none.
     */
    public void setDapParameters(@Nullable String dapParameters) {
        getOwnDapParametersProperty(getDebugMode()).setValue(this, ownValue(dapParameters));
    }

    /**
     * Returns the run configuration's own DAP parameters of its debug mode, as they are stored.
     *
     * @return the own DAP parameters, or an empty string if it has none.
     */
    @ApiStatus.Internal
    public @NotNull String getOwnDapParameters() {
        return getOwnDapParameters(getDebugMode());
    }

    /**
     * Returns the run configuration's own DAP parameters of the given debug mode, as they are stored: those of its
     * debug mode, or those of the other debug mode, which a run configuration of an earlier LSP4IJ stored too.
     *
     * @param debugMode the debug mode.
     * @return the own DAP parameters, or an empty string if it has none.
     */
    @ApiStatus.Internal
    public @NotNull String getOwnDapParameters(@NotNull DebugMode debugMode) {
        return Objects.requireNonNullElse(getOwnDapParametersProperty(debugMode).getValue(this), "");
    }

    /**
     * Keeps the debug configuration and the own DAP parameters of the debug mode only, as the run configuration stores
     * them once (#2559): those of the other debug mode, which a run configuration of an earlier LSP4IJ stored too, are
     * dropped. The run never used them, and a run configuration whose debug mode changes in its editor takes the first
     * debug configuration of its new debug mode.
     */
    @ApiStatus.Internal
    public void keepDebugConfigurationOfDebugModeOnly() {
        DebugMode other = getDebugMode() == DebugMode.ATTACH ? DebugMode.LAUNCH : DebugMode.ATTACH;
        getDebugConfigurationIdProperty(other).setValue(this, null);
        getOwnDapParametersProperty(other).setValue(this, null);
        if (format.getValue(this) == REFERS_TO_DEBUG_ADAPTER) {
            format.setValue(this, STORES_ONE_DEBUG_CONFIGURATION);
        }
    }

    /**
     * Returns the id of the launch configuration which the run configuration refers to in the Launch debug mode.
     *
     * @return the id, or an empty string for the first launch configuration, and in the Attach debug mode.
     * @deprecated since 0.31.0, a run configuration stores the debug configuration of its debug mode only (#2559): use
     * {@link #getDebugMode()} and {@link #getDebugConfigurationId()}.
     */
    @Deprecated(since = "0.31.0")
    public String getLaunchConfigurationId() {
        return getDebugConfigurationId(DebugMode.LAUNCH);
    }

    /**
     * Sets the id of the launch configuration which the run configuration refers to in the Launch debug mode, as a
     * preset of a plugin sets it, in whatever order it sets the debug mode. In the Attach debug mode the run doesn't
     * use it, and the run configuration doesn't keep it.
     *
     * @param launchConfigurationId the id, or a blank one for the first launch configuration.
     * @deprecated since 0.31.0, a run configuration stores the debug configuration of its debug mode only (#2559): use
     * {@link #setDebugMode(DebugMode)} and then {@link #setDebugConfigurationId(String)}.
     */
    @Deprecated(since = "0.31.0")
    public void setLaunchConfigurationId(String launchConfigurationId) {
        this.launchConfigurationId.setValue(this, ownValue(launchConfigurationId));
    }

    /**
     * Returns the DAP parameters (JSON) of a launch: the run configuration's own ones if it has some, and otherwise the
     * ones of the launch configuration of the debug adapter which it refers to ({@link #findDebugConfiguration}), as
     * they are written, with {@code ${file}} and {@code ${workspaceFolder}} not filled in: the run fills them. In the
     * Attach debug mode, those of the first launch configuration, which the run doesn't send.
     *
     * @return the DAP parameters of a launch, or an empty string if the launch configuration isn't found.
     * @implNote Since 0.31.0, it gives those of the debug configuration when the run configuration has none of its
     * own: setting what it gives back with {@link #setLaunchConfiguration(String)} would make them its own copy, which
     * a later change of the debug configuration doesn't reach. LSP4IJ itself reads them with
     * {@link #resolveLaunchConfiguration()}, and a run reads them through {@link #getDapParameters()}, which calls this
     * method, which the options of a plugin may override.
     * @deprecated since 0.31.0, a run configuration has the DAP parameters of its debug mode only (#2559): use
     * {@link #getDapParameters()}.
     */
    @Deprecated(since = "0.31.0")
    public String getLaunchConfiguration() {
        return resolveLaunchConfiguration();
    }

    /**
     * Returns the DAP parameters of a launch, as {@link #getLaunchConfiguration()}, for LSP4IJ itself.
     *
     * @return the DAP parameters of a launch, or an empty string if the launch configuration isn't found.
     */
    @ApiStatus.Internal
    public @NotNull String resolveLaunchConfiguration() {
        String own = launchConfiguration.getValue(this);
        return StringUtils.isNotBlank(own) ? own : getDebugConfigurationContent(DebugMode.LAUNCH);
    }

    /**
     * Sets the run configuration's own DAP parameters (JSON) of a launch, which override the ones of the launch
     * configuration which it refers to, as a preset of a plugin sets them, in whatever order it sets the debug mode. A
     * blank value refers to them again. In the Attach debug mode the run doesn't use them, and the run configuration
     * doesn't keep them.
     *
     * @param launchConfiguration the DAP parameters of a launch.
     * @deprecated since 0.31.0, a run configuration has the DAP parameters of its debug mode only (#2559): use
     * {@link #setDebugMode(DebugMode)} and then {@link #setDapParameters(String)}.
     */
    @Deprecated(since = "0.31.0")
    public void setLaunchConfiguration(String launchConfiguration) {
        this.launchConfiguration.setValue(this, ownValue(launchConfiguration));
    }

    /**
     * Returns the id of the attach configuration which the run configuration refers to in the Attach debug mode.
     *
     * @return the id, or an empty string for the first attach configuration, and in the Launch debug mode.
     * @deprecated since 0.31.0, a run configuration stores the debug configuration of its debug mode only (#2559): use
     * {@link #getDebugMode()} and {@link #getDebugConfigurationId()}.
     */
    @Deprecated(since = "0.31.0")
    public String getAttachConfigurationId() {
        return getDebugConfigurationId(DebugMode.ATTACH);
    }

    /**
     * Sets the id of the attach configuration which the run configuration refers to in the Attach debug mode, as a
     * preset of a plugin sets it, in whatever order it sets the debug mode. In the Launch debug mode the run doesn't
     * use it, and the run configuration doesn't keep it.
     *
     * @param attachConfigurationId the id, or a blank one for the first attach configuration.
     * @deprecated since 0.31.0, a run configuration stores the debug configuration of its debug mode only (#2559): use
     * {@link #setDebugMode(DebugMode)} and then {@link #setDebugConfigurationId(String)}.
     */
    @Deprecated(since = "0.31.0")
    public void setAttachConfigurationId(String attachConfigurationId) {
        this.attachConfigurationId.setValue(this, ownValue(attachConfigurationId));
    }

    /**
     * Returns the DAP parameters (JSON) of an attach: the run configuration's own ones if it has some, and otherwise
     * the ones of the attach configuration of the debug adapter which it refers to ({@link #findDebugConfiguration}),
     * as they are written, with {@code ${file}} and {@code ${workspaceFolder}} not filled in: the run fills them. In
     * the Launch debug mode, those of the first attach configuration, which the run doesn't send.
     *
     * @return the DAP parameters of an attach, or an empty string if the attach configuration isn't found.
     * @implNote Since 0.31.0, it gives those of the debug configuration when the run configuration has none of its
     * own: setting what it gives back with {@link #setAttachConfiguration(String)} would make them its own copy, which
     * a later change of the debug configuration doesn't reach. LSP4IJ itself reads them with
     * {@link #resolveAttachConfiguration()}, and a run reads them through {@link #getDapParameters()}, which calls this
     * method, which the options of a plugin may override.
     * @deprecated since 0.31.0, a run configuration has the DAP parameters of its debug mode only (#2559): use
     * {@link #getDapParameters()}.
     */
    @Deprecated(since = "0.31.0")
    public String getAttachConfiguration() {
        return resolveAttachConfiguration();
    }

    /**
     * Returns the DAP parameters of an attach, as {@link #getAttachConfiguration()}, for LSP4IJ itself.
     *
     * @return the DAP parameters of an attach, or an empty string if the attach configuration isn't found.
     */
    @ApiStatus.Internal
    public @NotNull String resolveAttachConfiguration() {
        String own = attachConfiguration.getValue(this);
        return StringUtils.isNotBlank(own) ? own : getDebugConfigurationContent(DebugMode.ATTACH);
    }

    /**
     * Sets the run configuration's own DAP parameters (JSON) of an attach, which override the ones of the attach
     * configuration which it refers to, as a preset of a plugin sets them, in whatever order it sets the debug mode. A
     * blank value refers to them again. In the Launch debug mode the run doesn't use them, and the run configuration
     * doesn't keep them.
     *
     * @param attachConfiguration the DAP parameters of an attach.
     * @deprecated since 0.31.0, a run configuration has the DAP parameters of its debug mode only (#2559): use
     * {@link #setDebugMode(DebugMode)} and then {@link #setDapParameters(String)}.
     */
    @Deprecated(since = "0.31.0")
    public void setAttachConfiguration(String attachConfiguration) {
        this.attachConfiguration.setValue(this, ownValue(attachConfiguration));
    }

    /**
     * Returns the debug configuration of the given debug mode which the run configuration refers to, among those of its
     * debug adapter, and the default ones without a debug adapter: the one of its id
     * ({@link #getDebugConfigurationId(DebugMode)}), and without an id the first one of that mode. The default one of a
     * mode stands in for the debug adapter when it has none of that mode, and its id is found too, as a run
     * configuration created from a file then refers to it (#2482).
     *
     * @param debugMode the debug mode.
     * @return the debug configuration, or null if none of its id is found.
     */
    @ApiStatus.Internal
    public @Nullable LaunchConfiguration findDebugConfiguration(@NotNull DebugMode debugMode) {
        return findDebugConfiguration(getDebugAdapterServer(), debugMode, getDebugConfigurationId(debugMode));
    }

    /**
     * Returns the debug configuration of the given debug mode and id among those of the given debug adapter, as
     * {@link #findDebugConfiguration(DebugMode)} finds the one which a run configuration refers to, for the editor of a
     * run configuration, which shows it before it is applied.
     *
     * @param server    the debug adapter, or null if there is none, or if it isn't found.
     * @param debugMode the debug mode.
     * @param id        the id of the debug configuration, or a blank one for the first one of the debug mode.
     * @return the debug configuration, or null if none of its id is found.
     */
    @ApiStatus.Internal
    public static @Nullable LaunchConfiguration findDebugConfiguration(@Nullable DebugAdapterServerDefinition server,
                                                                       @NotNull DebugMode debugMode,
                                                                       @Nullable String id) {
        List<LaunchConfiguration> configurations = server != null
                ? Objects.requireNonNullElse(server.getFactory().getLaunchConfigurations(), List.of())
                : DEFAULT_LAUNCH_CONFIGURATIONS;
        if (StringUtils.isBlank(id)) {
            LaunchConfiguration first = findFirst(configurations, debugMode);
            return first != null ? first : findFirst(DEFAULT_LAUNCH_CONFIGURATIONS, debugMode);
        }
        // Of the debug mode too: a launch and an attach of a debug adapter may have the same id
        return Stream.concat(configurations.stream(), DEFAULT_LAUNCH_CONFIGURATIONS.stream())
                .filter(configuration -> id.equals(configuration.getId()) && configuration.getType() == debugMode)
                .findFirst()
                .orElse(null);
    }

    private static @Nullable LaunchConfiguration findFirst(@NotNull List<LaunchConfiguration> configurations,
                                                           @NotNull DebugMode debugMode) {
        return debugMode == DebugMode.ATTACH
                ? LaunchConfiguration.findAttachConfiguration(configurations)
                : LaunchConfiguration.findLaunchConfiguration(configurations);
    }

    private @NotNull String getDebugConfigurationContent(@NotNull DebugMode debugMode) {
        LaunchConfiguration configuration = findDebugConfiguration(debugMode);
        return configuration != null ? Objects.requireNonNullElse(configuration.getContent(), "") : "";
    }

    // Mappings settings

    /**
     * Returns the mappings of the files which the debug adapter debugs: the run configuration's own ones, if it has
     * some, and otherwise the ones of its debug adapter.
     *
     * @return the run configuration's own mappings as they are stored, which a change changes as before 0.31.0, also
     * when there are none and its debug adapter has none either, or else copies of those of its debug adapter, which
     * can't be changed.
     * @deprecated since 0.31.0, the mappings belong to the debug adapter which the run configuration refers to
     * ({@link #getServerId()}): a run configuration has its own ones only to override them.
     */
    @Deprecated(since = "0.31.0")
    public List<ServerMappingSettings> getServerMappings() {
        List<ServerMappingSettings> own = serverMappings.getValue(this);
        if (own != null && (!own.isEmpty() || resolveServerMappings().isEmpty())) {
            return own;
        }
        // Copies, so that a caller which changes them doesn't change the mappings of the debug adapter, and that
        // setServerMappings(getServerMappings()) doesn't share them with it
        return resolveServerMappings().stream().map(ServerMappingSettings::copy).toList();
    }

    /**
     * Sets the run configuration's own mappings, which override the ones of its debug adapter. No mappings refer to
     * the ones of the debug adapter again.
     *
     * @param serverMappings the mappings.
     */
    public void setServerMappings(List<ServerMappingSettings> serverMappings) {
        this.serverMappings.setValue(this, serverMappings);
    }

    /**
     * Returns the mappings to use: the run configuration's own ones if it has some, and otherwise those of its debug
     * adapter, the language mappings and then the file type mappings of a user-defined one.
     *
     * @return the mappings to use.
     */
    @ApiStatus.Internal
    public @NotNull List<ServerMappingSettings> resolveServerMappings() {
        List<ServerMappingSettings> own = serverMappings.getValue(this);
        if (own != null && !own.isEmpty()) {
            return own;
        }
        // Never a list of the debug adapter itself: as it reads stored mappings, the deserializer of the options clears
        // the list which the getter gives, when it can be changed, before it sets the stored ones
        var server = getDebugAdapterServer();
        if (server instanceof UserDefinedDebugAdapterServerDefinition userDefinedServer) {
            return Stream.concat(userDefinedServer.getLanguageMappings().stream(),
                    userDefinedServer.getFileTypeMappings().stream()).toList();
        }
        return server != null ? server.getMappingSettings() : List.of();
    }

    // Server settings

    public String getServerId() {
        return serverId.getValue(this);
    }

    public void setServerId(String serverId) {
        this.serverId.setValue(this, serverId);
    }

    /**
     * Returns true if the run configuration refers to a debug adapter: its id is set, and isn't the one of
     * {@link UserDefinedDebugAdapterServerDefinition#NONE}, which the settings editor of an older LSP4IJ stored for
     * none. The debug adapter of that id may not be found ({@link #getDebugAdapterServer()}).
     *
     * @return true if the run configuration refers to a debug adapter.
     */
    @ApiStatus.Internal
    public boolean hasDebugAdapterId() {
        return isDebugAdapterId(getServerId());
    }

    /**
     * Returns true if the given id, as a run configuration stores it, names a debug adapter: it is set, and isn't the
     * one of {@link UserDefinedDebugAdapterServerDefinition#NONE}, which the settings editor of an older LSP4IJ stored
     * for none.
     *
     * @param serverId the id of the debug adapter, as it is stored.
     * @return true if the id names a debug adapter, which may not be found.
     */
    @ApiStatus.Internal
    public static boolean isDebugAdapterId(@Nullable String serverId) {
        return StringUtils.isNotBlank(serverId) && !UserDefinedDebugAdapterServerDefinition.NONE.getId().equals(serverId);
    }

    /**
     * Returns the name of the debug adapter: the run configuration's own one, if it has one, and otherwise the one of
     * its debug adapter.
     *
     * @return the name of the debug adapter, or an empty string if there is none.
     * @deprecated since 0.31.0, the name belongs to the debug adapter which the run configuration refers to
     * ({@link #getServerId()}): a run configuration has its own one only to override it.
     */
    @Deprecated(since = "0.31.0")
    public String getServerName() {
        return resolveServerName();
    }

    public void setServerName(String serverName) {
        this.serverName.setValue(this, ownValue(serverName));
    }

    /**
     * Returns the name of the debug adapter to show: the run configuration's own one if it has one, and otherwise the
     * one of its debug adapter.
     *
     * @return the name of the debug adapter, or an empty string if there is none.
     */
    @ApiStatus.Internal
    public @NotNull String resolveServerName() {
        String own = serverName.getValue(this);
        if (StringUtils.isNotBlank(own)) {
            return own;
        }
        var server = getDebugAdapterServer();
        return server != null ? server.getName() : "";
    }

    /**
     * Returns the name which the debug adapter had when the run configuration was made to refer to it: when it was
     * chosen in the editor, when the run configuration was created from a file, or when the migration of #2556 made it
     * refer to it. It names the debug adapter when it isn't found, and isn't an own value, which would override the
     * name of the debug adapter.
     *
     * @return the last known name of the debug adapter, or null if none is known.
     */
    @ApiStatus.Internal
    public @Nullable String getLastKnownServerName() {
        return lastKnownServerName.getValue(this);
    }

    /**
     * Sets the name of the debug adapter which the run configuration is made to refer to
     * ({@link #getLastKnownServerName()}).
     *
     * @param lastKnownServerName the name of the debug adapter, or a blank value for none.
     */
    @ApiStatus.Internal
    public void setLastKnownServerName(@Nullable String lastKnownServerName) {
        this.lastKnownServerName.setValue(this, ownValue(lastKnownServerName));
    }

    /**
     * Returns how the editor and the checks of the run configuration name the debug adapter of the given id, which
     * isn't found: by its last known name and its id, or by its id alone if no name is known. The name is the last
     * known one ({@link #getLastKnownServerName()}), else the own name of a run configuration of an older LSP4IJ,
     * which copied it.
     *
     * @param serverId the id of the debug adapter.
     * @return the name of the debug adapter which isn't found.
     */
    @ApiStatus.Internal
    public @NotNull String getMissingDebugAdapterLabel(@NotNull String serverId) {
        String name = StringUtils.isNotBlank(getLastKnownServerName()) ? getLastKnownServerName() : getOwnServerName();
        return StringUtils.isNotBlank(name)
                ? DAPBundle.message("dap.settings.editor.server.nameAndId", name.trim(), serverId)
                : serverId;
    }

    /**
     * Returns the URL of the debug adapter: the run configuration's own one, if it has one, and otherwise the one of
     * its user-defined debug adapter.
     *
     * @return the URL of the debug adapter, or an empty string if there is none.
     * @deprecated since 0.31.0, the URL belongs to the debug adapter which the run configuration refers to
     * ({@link #getServerId()}): a run configuration has its own one only to override it.
     */
    @Deprecated(since = "0.31.0")
    public String getServerUrl() {
        return resolveServerUrl();
    }

    public void setServerUrl(String serverUrl) {
        this.serverUrl.setValue(this, ownValue(serverUrl));
    }

    /**
     * Returns the URL of the debug adapter: the run configuration's own one if it has one, and otherwise the one of its
     * user-defined debug adapter.
     *
     * @return the URL of the debug adapter, or an empty string if there is none.
     */
    @ApiStatus.Internal
    public @NotNull String resolveServerUrl() {
        String own = serverUrl.getValue(this);
        if (StringUtils.isNotBlank(own)) {
            return own;
        }
        return getDebugAdapterServer() instanceof UserDefinedDebugAdapterServerDefinition server
                ? Objects.requireNonNullElse(server.getUrl(), "")
                : "";
    }

    /**
     * Returns the command which starts the debug adapter, as {@link #getCommand()}.
     *
     * @return the command which starts the debug adapter.
     * @deprecated since 0.31.0, the command belongs to the debug adapter which the run configuration refers to
     * ({@link #getServerId()}): a run configuration has its own one only to override it.
     */
    @Override
    @Deprecated(since = "0.31.0")
    public String getCommandLine() {
        return resolveCommand();
    }

    /**
     * Sets the run configuration's own command, which overrides the one of its debug adapter, as
     * {@link #setCommand(String)}.
     *
     * @param commandLine the command.
     */
    @Override
    public void setCommandLine(String commandLine) {
        setCommand(commandLine);
    }

    /**
     * Returns the command to execute to start the Debug Adapter Protocol server: the run configuration's own one, if it
     * has one, and otherwise the one of its user-defined debug adapter.
     *
     * <p>
     * ex : node path/to/js-debug/src/dapDebugServer.js ${port}
     * </p>
     *
     * @return the command to execute to start the Debug Adapter Protocol server.
     * @deprecated since 0.31.0, the command belongs to the debug adapter which the run configuration refers to
     * ({@link #getServerId()}): a run configuration has its own one only to override it.
     */
    @Deprecated(since = "0.31.0")
    public String getCommand() {
        return resolveCommand();
    }

    /**
     * Set the run configuration's own command to execute to start the Debug Adapter Protocol server, which overrides
     * the one of its debug adapter. A blank command refers to the one of the debug adapter again.
     *
     * <p>
     * ex : node path/to/js-debug/src/dapDebugServer.js ${port}
     * </p>
     *
     * @param command the command to execute to start the Debug Adapter Protocol server.
     */
    public void setCommand(String command) {
        this.command.setValue(this, ownValue(command));
    }

    /**
     * Returns the command which starts the debug adapter: the run configuration's own one if it has one, and otherwise
     * the current one of its user-defined debug adapter, as an installer may have updated it.
     *
     * @return the command which starts the debug adapter, or an empty string if there is none.
     */
    @ApiStatus.Internal
    public @NotNull String resolveCommand() {
        String own = command.getValue(this);
        if (StringUtils.isNotBlank(own)) {
            return own;
        }
        return getDebugAdapterServer() instanceof CommandLineUpdater server
                ? Objects.requireNonNullElse(server.getCommandLine(), "")
                : "";
    }

    /**
     * Retrieves the current strategy used to wait for the debug server: the run configuration's own one, if it has
     * one, and otherwise the one of its user-defined debug adapter.
     *
     * @return the current {@link DebugServerWaitStrategy} instance.
     * @deprecated since 0.31.0, how to wait for the debug server belongs to the debug adapter which the run
     * configuration refers to ({@link #getServerId()}): a run configuration has its own one only to override it.
     */
    @Deprecated(since = "0.31.0")
    public DebugServerWaitStrategy getDebugServerWaitStrategy() {
        return resolveDebugServerWait().strategy();
    }

    /**
     * Set the current strategy used to wait for the debug server. {@link DebugServerWaitStrategy#TRACE}, a connect
     * timeout or a debug server ready pattern makes how the run configuration itself waits, which overrides how its
     * debug adapter is waited for: {@link DebugServerWaitStrategy#TIMEOUT} with neither is none.
     */
    public void setDebugServerWaitStrategy(@NotNull DebugServerWaitStrategy debugServerWaitStrategy) {
        this.debugServerWaitStrategy.setValue(this, debugServerWaitStrategy.name());
    }

    /**
     * Returns the timeout to use when the DAP client must connect to the DAP server, and 0 otherwise: the run
     * configuration's own one, if it has one, and otherwise the one of its user-defined debug adapter.
     *
     * @return the timeout to use when the DAP client must connect to the DAP server, and 0 otherwise.
     * @deprecated since 0.31.0, how to wait for the debug server belongs to the debug adapter which the run
     * configuration refers to ({@link #getServerId()}): a run configuration has its own one only to override it.
     */
    @Deprecated(since = "0.31.0")
    public int getConnectTimeout() {
        return resolveDebugServerWait().connectTimeout();
    }

    /**
     * Set the timeout to use when the DAP client must connect to the DAP server, and 0 otherwise.
     *
     * @param connectTimeout the timeout.
     */
    public void setConnectTimeout(int connectTimeout) {
        this.connectTimeout.setValue(this, connectTimeout);
    }

    /**
     * Returns the pattern of the trace which says that the debug server is ready: the run configuration's own one, if
     * it has one, and otherwise the one of its user-defined debug adapter.
     *
     * @return the debug server ready pattern, or an empty string if there is none.
     * @deprecated since 0.31.0, how to wait for the debug server belongs to the debug adapter which the run
     * configuration refers to ({@link #getServerId()}): a run configuration has its own one only to override it.
     */
    @Deprecated(since = "0.31.0")
    public String getDebugServerReadyPattern() {
        return resolveDebugServerWait().readyPattern();
    }

    public void setDebugServerReadyPattern(String debugServerReadyPattern) {
        this.debugServerReadyPattern.setValue(this, ownValue(debugServerReadyPattern));
    }

    /**
     * Returns how the client waits for the debug adapter to be ready. The strategy, the connect timeout and the ready
     * pattern override the debug adapter together: the run configuration's own ones if any of them isn't the default,
     * and otherwise the ones of its user-defined debug adapter
     * ({@link UserDefinedDebugAdapterServerDefinition#getDebugServerWaitStrategy()}).
     *
     * @return how the client waits for the debug adapter to be ready.
     */
    @ApiStatus.Internal
    public @NotNull DebugServerWait resolveDebugServerWait() {
        DebugServerWait own = getOwnDebugServerWait();
        if (own != null) {
            // The three values as they are stored, and not only those in effect: the serializer writes them through
            // the deprecated getters, which give these, so that a value which the strategy doesn't use, as the timeout
            // of a TRACE which an older LSP4IJ stored, is written again as it was read rather than lost
            return own;
        }
        if (isCopyOfDebugAdapter()) {
            // No wait, which an older LSP4IJ copied from the debug adapter, as one which isn't migrated, being shared,
            // still runs with, rather than the current wait of the debug adapter, for a command which may not print
            // what it waits for
            return DebugServerWait.NONE;
        }
        if (getDebugAdapterServer() instanceof UserDefinedDebugAdapterServerDefinition server) {
            return DebugServerWait.ofDebugAdapter(server.getConnectTimeout(), server.getDebugServerReadyPattern());
        }
        return DebugServerWait.NONE;
    }

    private boolean hasOwnDebugServerWait() {
        // As the serializer sees it: a stored value which isn't the default
        return !debugServerWaitStrategy.isEqualToDefault()
                || connectTimeout.getValue(this) != 0
                || StringUtils.isNotBlank(debugServerReadyPattern.getValue(this));
    }

    /**
     * Returns the given value as an own value is stored: null if it is blank, which refers to the value of the debug
     * adapter.
     */
    private static @Nullable String ownValue(@Nullable String value) {
        return StringUtils.isBlank(value) ? null : value;
    }

    /**
     * Returns the address which an attach connects to: the run configuration's own one if it has one, and otherwise
     * the one of the attach of its user-defined debug adapter.
     *
     * @return the attach address, or an empty string if there is none.
     * @implNote Since 0.31.0, it gives the one of the debug adapter when the run configuration has none of its own:
     * setting what it gives back with {@link #setAttachAddress(String)} would make it its own one, which a later change
     * of the debug adapter doesn't reach. LSP4IJ itself reads it with {@link #resolveAttachAddress()}.
     */
    @Override
    public @Nullable String getAttachAddress() {
        return resolveAttachAddress();
    }

    /**
     * Returns the address which an attach connects to, as {@link #getAttachAddress()}, for LSP4IJ itself.
     *
     * @return the attach address, or an empty string if there is none.
     */
    @ApiStatus.Internal
    public @NotNull String resolveAttachAddress() {
        String own = attachAddress.getValue(this);
        if (StringUtils.isNotBlank(own)) {
            return own;
        }
        return getDebugAdapterServer() instanceof UserDefinedDebugAdapterServerDefinition server
                && StringUtils.isNotBlank(server.getAttachAddress())
                ? server.getAttachAddress()
                : "";
    }

    @Override
    public void setAttachAddress(@Nullable String attachAddress) {
        this.attachAddress.setValue(this, ownValue(attachAddress));
    }

    /**
     * Returns the port which an attach connects to: the run configuration's own one if it has one, and otherwise the
     * one of the attach of its user-defined debug adapter.
     *
     * @return the attach port, or an empty string if there is none.
     * @implNote Since 0.31.0, it gives the one of the debug adapter when the run configuration has none of its own:
     * setting what it gives back with {@link #setAttachPort(String)} would make it its own one, which a later change of
     * the debug adapter doesn't reach. LSP4IJ itself reads it with {@link #resolveAttachPort()}.
     */
    @Override
    public @Nullable String getAttachPort() {
        return resolveAttachPort();
    }

    /**
     * Returns the port which an attach connects to, as {@link #getAttachPort()}, for LSP4IJ itself.
     *
     * @return the attach port, or an empty string if there is none.
     */
    @ApiStatus.Internal
    public @NotNull String resolveAttachPort() {
        String own = attachPort.getValue(this);
        if (StringUtils.isNotBlank(own)) {
            return own;
        }
        return getDebugAdapterServer() instanceof UserDefinedDebugAdapterServerDefinition server
                && StringUtils.isNotBlank(server.getAttachPort())
                ? server.getAttachPort()
                : "";
    }

    @Override
    public void setAttachPort(@Nullable String attachPort) {
        this.attachPort.setValue(this, ownValue(attachPort));
    }

    /**
     * Returns the run configuration's own attach address, as it is stored.
     *
     * @return the own attach address, or an empty string if it has none.
     */
    @ApiStatus.Internal
    public @NotNull String getOwnAttachAddress() {
        return Objects.requireNonNullElse(attachAddress.getValue(this), "");
    }

    /**
     * Returns the run configuration's own attach port, as it is stored.
     *
     * @return the own attach port, or an empty string if it has none.
     */
    @ApiStatus.Internal
    public @NotNull String getOwnAttachPort() {
        return Objects.requireNonNullElse(attachPort.getValue(this), "");
    }

    /**
     * Returns true if an attach starts the debug adapter. The run uses the run configuration's value: its debug adapter
     * only gives it a first value, when a run configuration is created for it, or chooses it in its editor, until the
     * debug adapter has a transport (#2563).
     *
     * @return true if an attach starts the debug adapter.
     */
    @Override
    public boolean isAttachStartServer() {
        return attachStartServer.getValue(this);
    }

    @Override
    public void setAttachStartServer(boolean attachStartServer) {
        this.attachStartServer.setValue(this, attachStartServer);
    }

    // Installer settings

    /**
     * Returns the installer (JSON) of the debug adapter: the run configuration's own one, if it has one, and otherwise
     * the one of its user-defined debug adapter. A run doesn't run it as it starts, the installer of its debug adapter
     * does: only the Installer tab of a debug session whose debug adapter isn't user-defined shows it.
     *
     * @return the installer, or an empty string if there is none.
     * @deprecated since 0.31.0, the installer belongs to the debug adapter which the run configuration refers to
     * ({@link #getServerId()}), and the run configuration's own one will be removed (#2565).
     */
    @Deprecated(since = "0.31.0", forRemoval = true)
    public String getInstallerConfiguration() {
        return resolveInstallerConfiguration();
    }

    /**
     * Sets the run configuration's own installer (JSON). A run doesn't run it as it starts, the installer of its debug
     * adapter does: only the Installer tab of a debug session whose debug adapter isn't user-defined shows it.
     *
     * @param installerConfiguration the installer.
     * @deprecated since 0.31.0, the installer belongs to the debug adapter which the run configuration refers to
     * ({@link #getServerId()}), and the run configuration's own one will be removed (#2565).
     */
    @Deprecated(since = "0.31.0", forRemoval = true)
    public void setInstallerConfiguration(String installerConfiguration) {
        setOwnInstallerConfiguration(installerConfiguration);
    }

    /**
     * Sets the run configuration's own installer (JSON), as {@link #setInstallerConfiguration(String)} does, for
     * LSP4IJ itself, which doesn't call the API which it deprecates. A blank value removes it.
     *
     * @param installerConfiguration the installer, or a blank value.
     */
    @ApiStatus.Internal
    public void setOwnInstallerConfiguration(@Nullable String installerConfiguration) {
        this.installerConfiguration.setValue(this, ownValue(installerConfiguration));
    }

    /**
     * Returns the installer (JSON) of the debug adapter: the run configuration's own one if it has one, and otherwise
     * the one of its user-defined debug adapter.
     *
     * @return the installer, or an empty string if there is none.
     */
    @ApiStatus.Internal
    public @NotNull String resolveInstallerConfiguration() {
        String own = installerConfiguration.getValue(this);
        if (StringUtils.isNotBlank(own)) {
            return own;
        }
        return getDebugAdapterServer() instanceof UserDefinedDebugAdapterServerDefinition server
                ? Objects.requireNonNullElse(server.getInstallerConfiguration(), "")
                : "";
    }

    /**
     * Returns the extractor of the address which the debug adapter prints when it is ready, for the debug server ready
     * pattern in use ({@link #resolveDebugServerWait()}).
     *
     * @return the extractor, or null if there is no debug server ready pattern.
     */
    public @Nullable NetworkAddressExtractor getNetworkAddressExtractor() {
        return getNetworkAddressExtractor(resolveDebugServerWait().readyPattern());
    }

    /**
     * Returns the extractor of the address which the debug adapter prints when it is ready, for the given debug server
     * ready pattern, which the caller read with the strategy of the same wait, as a change of the settings of the debug
     * adapter may come between two reads.
     *
     * @param pattern the debug server ready pattern.
     * @return the extractor, or null if the pattern is blank.
     */
    @ApiStatus.Internal
    public @Nullable NetworkAddressExtractor getNetworkAddressExtractor(@Nullable String pattern) {
        if (StringUtils.isBlank(pattern)) {
            return null;
        }
        PatternExtractor cached = networkAddressExtractor;
        if (cached != null && cached.pattern().equals(pattern)) {
            return cached.extractor();
        }
        var extractor = new NetworkAddressExtractor(pattern);
        networkAddressExtractor = new PatternExtractor(pattern, extractor);
        return extractor;
    }

    // Own values

    /**
     * Returns the run configuration's own command, as it is stored.
     *
     * @return the own command, or an empty string if it has none.
     */
    @ApiStatus.Internal
    public @NotNull String getOwnCommand() {
        return Objects.requireNonNullElse(command.getValue(this), "");
    }

    /**
     * Returns how the run configuration itself waits for the debug adapter, as it is stored.
     *
     * @return the own wait, or null if it has none.
     */
    @ApiStatus.Internal
    public @Nullable DebugServerWait getOwnDebugServerWait() {
        return hasOwnDebugServerWait()
                ? new DebugServerWait(DebugServerWaitStrategy.get(debugServerWaitStrategy.getValue(this)),
                connectTimeout.getValue(this),
                Objects.requireNonNullElse(debugServerReadyPattern.getValue(this), ""))
                : null;
    }

    /**
     * Returns the run configuration's own mappings, as they are stored.
     *
     * @return the own mappings, or an empty list if it has none.
     */
    @ApiStatus.Internal
    public @NotNull List<ServerMappingSettings> getOwnServerMappings() {
        return Objects.requireNonNullElse(serverMappings.getValue(this), List.of());
    }

    /**
     * Returns the run configuration's own name of the debug adapter, as it is stored.
     *
     * @return the own name, or an empty string if it has none.
     */
    @ApiStatus.Internal
    public @NotNull String getOwnServerName() {
        return Objects.requireNonNullElse(serverName.getValue(this), "");
    }

    /**
     * Returns the run configuration's own URL of the debug adapter, as it is stored.
     *
     * @return the own URL, or an empty string if it has none.
     */
    @ApiStatus.Internal
    public @NotNull String getOwnServerUrl() {
        return Objects.requireNonNullElse(serverUrl.getValue(this), "");
    }

    /**
     * Returns the run configuration's own installer (JSON), as it is stored.
     *
     * @return the own installer, or an empty string if it has none.
     */
    @ApiStatus.Internal
    public @NotNull String getOwnInstallerConfiguration() {
        return Objects.requireNonNullElse(installerConfiguration.getValue(this), "");
    }

    /**
     * Returns the settings of the debug adapter which the run configuration overrides with its own values, but its
     * environment variables, which {@link DAPRunConfiguration#getOwnDebugAdapterFields()} adds: use that one.
     *
     * @return the settings of the debug adapter which the run configuration overrides, but its environment variables.
     */
    @NotNull EnumSet<DebugAdapterField> getOwnDebugAdapterFields() {
        var fields = EnumSet.noneOf(DebugAdapterField.class);
        if (StringUtils.isNotBlank(command.getValue(this))) {
            fields.add(DebugAdapterField.COMMAND);
        }
        if (hasOwnDebugServerWait()) {
            fields.add(DebugAdapterField.DEBUG_SERVER_WAIT);
        }
        List<ServerMappingSettings> mappings = serverMappings.getValue(this);
        if (mappings != null && !mappings.isEmpty()) {
            fields.add(DebugAdapterField.SERVER_MAPPINGS);
        }
        if (StringUtils.isNotBlank(serverName.getValue(this))) {
            fields.add(DebugAdapterField.SERVER_NAME);
        }
        if (StringUtils.isNotBlank(serverUrl.getValue(this))) {
            fields.add(DebugAdapterField.SERVER_URL);
        }
        if (StringUtils.isNotBlank(installerConfiguration.getValue(this))) {
            fields.add(DebugAdapterField.INSTALLER_CONFIGURATION);
        }
        return fields;
    }

    /**
     * Removes the run configuration's own values of the settings of the debug adapter, but its environment variables,
     * which {@link DAPRunConfiguration#clearOwnDebugAdapterFields()} removes too: use that one. The run configuration
     * then uses those of its debug adapter.
     */
    void clearOwnDebugAdapterFields() {
        setCommand("");
        setDebugServerWaitStrategy(DebugServerWait.NONE.strategy());
        setConnectTimeout(DebugServerWait.NONE.connectTimeout());
        setDebugServerReadyPattern(DebugServerWait.NONE.readyPattern());
        setServerMappings(new ArrayList<>());
        setServerName("");
        setServerUrl("");
        setOwnInstallerConfiguration("");
    }

    /**
     * Copies the stored values of these options into the given ones, as they are stored: the references to the debug
     * adapter and to its debug configurations, and the own values, which stay own values, without the values that they
     * refer to.
     *
     * @param target the options to copy into.
     */
    @ApiStatus.Internal
    public void copyRawTo(@NotNull DAPRunConfigurationOptions target) {
        // Each value as it is stored, a default one included: a text set to its default "" would be stored as none,
        // which isn't the default, and which the copy would then write
        // Configuration
        target.file.setValue(file);
        target.workingDirectory.setValue(workingDirectory);
        target.debugMode.setValue(debugMode);
        target.launchConfigurationId.setValue(launchConfigurationId);
        target.launchConfiguration.setValue(launchConfiguration);
        target.attachConfigurationId.setValue(attachConfigurationId);
        target.attachConfiguration.setValue(attachConfiguration);
        target.attachAddress.setValue(attachAddress);
        target.attachPort.setValue(attachPort);
        target.attachStartServer.setValue(attachStartServer);
        target.setServerTrace(getServerTrace());

        // Mappings, as copies, which the two run configurations don't share
        List<ServerMappingSettings> mappings = serverMappings.getValue(this);
        target.serverMappings.setValue(target, mappings != null
                ? new ArrayList<>(mappings.stream().map(ServerMappingSettings::copy).toList())
                : new ArrayList<>());

        // Server
        target.serverId.setValue(serverId);
        target.serverName.setValue(serverName);
        target.lastKnownServerName.setValue(lastKnownServerName);
        target.serverUrl.setValue(serverUrl);
        target.command.setValue(command);
        target.debugServerWaitStrategy.setValue(debugServerWaitStrategy);
        target.connectTimeout.setValue(connectTimeout);
        target.debugServerReadyPattern.setValue(debugServerReadyPattern);

        // Installer
        target.installerConfiguration.setValue(installerConfiguration);

        target.format.setValue(format);
    }

    /**
     * Returns true if an LSP4IJ before 0.31.0 stored the run configuration, with a copy of its debug adapter: its
     * environment variables and its wait are those it runs with, also when they are the default ones, and not those of
     * its debug adapter, until the migration ({@link DAPRunConfigurationMigration}) or its editor converts it.
     *
     * @return true if the run configuration has a copy of its debug adapter.
     */
    @ApiStatus.Internal
    public boolean isCopyOfDebugAdapter() {
        return format.getValue(this) == COPIES_DEBUG_ADAPTER;
    }

    /**
     * Returns true if the run configuration may store the debug configurations of both debug modes, as an LSP4IJ before
     * 0.31.0 and a development build of 0.31.0 stored them, rather than the one of its debug mode only (#2559).
     *
     * @return true if the run configuration may store the debug configurations of both debug modes.
     */
    @ApiStatus.Internal
    public boolean mayStoreBothDebugConfigurations() {
        return format.getValue(this) < STORES_ONE_DEBUG_CONFIGURATION;
    }

    /**
     * Returns the format of the stored run configuration, for the serializer, which reads and writes the options
     * through their getters and setters: use {@link #isCopyOfDebugAdapter()}.
     *
     * @return 0 for a copy of the debug adapter, 1 for a run configuration which refers to it, as a development build
     * of 0.31.0 stored it, and 2 for one which refers to it and stores the debug configuration of its debug mode only.
     */
    @ApiStatus.Internal
    public int getFormat() {
        return format.getValue(this);
    }

    /**
     * Sets the format of the stored run configuration, for the serializer: use {@link #setRefersToDebugAdapter()}.
     *
     * @param format 0 for a copy of the debug adapter, 1 for a run configuration which refers to it, as a development
     *               build of 0.31.0 stored it, and 2 for one which refers to it and stores the debug configuration of
     *               its debug mode only.
     */
    @ApiStatus.Internal
    public void setFormat(int format) {
        this.format.setValue(this, format);
    }

    /**
     * Marks the run configuration as one whose own values override those of its debug adapter: a new one, or one which
     * the migration examined, which it then doesn't examine again, so that an own value which equals the debug
     * adapter's on purpose stays. It keeps the debug configuration of its debug mode only, which such a run
     * configuration stores once ({@link #keepDebugConfigurationOfDebugModeOnly()}).
     */
    @ApiStatus.Internal
    public void setRefersToDebugAdapter() {
        keepDebugConfigurationOfDebugModeOnly();
        format.setValue(this, STORES_ONE_DEBUG_CONFIGURATION);
    }

    /**
     * Marks the run configuration as one which a development build of 0.31.0 stored: it refers to its debug adapter,
     * and may store the debug configurations of both debug modes.
     */
    @TestOnly
    public void setStoredByADevelopmentBuild() {
        format.setValue(this, REFERS_TO_DEBUG_ADAPTER);
    }

    /**
     * Marks the run configuration as one which an LSP4IJ before 0.31.0 stored, with a copy of its debug adapter.
     */
    @TestOnly
    public void setCopyOfDebugAdapter() {
        format.setValue(this, COPIES_DEBUG_ADAPTER);
    }

    /**
     * Returns the debug adapter which the run configuration refers to, and null otherwise.
     *
     * @return the debug adapter which the run configuration refers to, or null if it refers to none, or if the one of
     * its id isn't found, as one which was removed from the settings, or whose plugin isn't installed.
     */
    public @Nullable DebugAdapterServerDefinition getDebugAdapterServer() {
        if (!hasDebugAdapterId()) {
            // No id, or the id of NONE, which the settings editor of an older LSP4IJ stored for none
            return null;
        }
        return DebugAdapterManager.getInstance().getDebugAdapterServerById(getServerId());
    }

    @Override
    public boolean isDebuggableFile(@NotNull VirtualFile file, @NotNull Project project) {
        // Match mappings?
        for (var mapping : resolveServerMappings()) {
            // Match file type?
            String fileType = mapping.getFileType();
            if (StringUtils.isNotBlank(fileType)) {
                if (fileType.equals(file.getFileType().getName())) {
                    return true;
                }
            }
            // Match file name patterns?
            if (mapping.getFileNamePatterns() != null) {
                for (var pattern : mapping.getFileNamePatterns()) {
                    var p = FileNameMatcherFactory.getInstance().createMatcher(pattern);
                    if (p.acceptsCharSequence(file.getName())) {
                        return true;
                    }
                }
            }
            // Match language?
            String language = mapping.getLanguage();
            if (StringUtils.isNotBlank(language)) {
                Language fileLanguage = LSPIJUtils.getFileLanguage(file, project);
                if (fileLanguage != null && language.equals(fileLanguage.getID())) {
                    return true;
                }
            }
        }
        return false;
    }

}
