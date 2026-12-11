/*******************************************************************************
 * Copyright (c) 2026 Red Hat, Inc.
 * Distributed under license by Red Hat, Inc. All rights reserved.
 * This program is made available under the terms of the
 * Eclipse Public License v2.0 which accompanies this distribution,
 * and is available at https://www.eclipse.org/legal/epl-v20.html
 *
 * Contributors:
 * Red Hat, Inc. - initial API and implementation
 ******************************************************************************/
package com.redhat.devtools.lsp4ij.dap.configurations;

import com.intellij.execution.RunManager;
import com.intellij.execution.RunnerAndConfigurationSettings;
import com.intellij.execution.configuration.EnvironmentVariablesData;
import com.intellij.execution.configurations.ConfigurationFactory;
import com.intellij.execution.configurations.ConfigurationTypeBase;
import com.intellij.execution.configurations.RunConfiguration;
import com.intellij.execution.impl.RunManagerImpl;
import com.intellij.icons.AllIcons;
import com.intellij.ide.nls.NlsMessages;
import com.intellij.notification.Notification;
import com.intellij.notification.NotificationType;
import com.intellij.notification.Notifications;
import com.intellij.openapi.components.BaseState;
import com.intellij.openapi.components.PathMacroManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.util.JDOMUtil;
import com.intellij.openapi.util.NotNullLazyValue;
import com.intellij.testFramework.LoggedErrorProcessor;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.intellij.ui.HyperlinkLabel;
import com.intellij.ui.components.JBList;
import com.intellij.util.ui.UIUtil;
import com.redhat.devtools.lsp4ij.LSPNotificationConstants;
import com.redhat.devtools.lsp4ij.dap.DAPBundle;
import com.redhat.devtools.lsp4ij.dap.DebugAdapterManager;
import com.redhat.devtools.lsp4ij.dap.DebugMode;
import com.redhat.devtools.lsp4ij.dap.DebugServerWaitStrategy;
import com.redhat.devtools.lsp4ij.dap.LaunchConfiguration;
import com.redhat.devtools.lsp4ij.dap.configurations.DAPRunConfigurationOptions.DebugAdapterField;
import com.redhat.devtools.lsp4ij.dap.configurations.DAPRunConfigurationOptions.DebugServerWait;
import com.redhat.devtools.lsp4ij.dap.definitions.DebugAdapterServerDefinition;
import com.redhat.devtools.lsp4ij.dap.definitions.userdefined.UserDefinedDebugAdapterServerDefinition;
import com.redhat.devtools.lsp4ij.dap.descriptors.DebugAdapterDescriptorFactory;
import com.redhat.devtools.lsp4ij.dap.settings.UserDefinedDebugAdapterServerSettings;
import com.redhat.devtools.lsp4ij.server.definition.ServerMapping;
import com.redhat.devtools.lsp4ij.templates.ServerMappingSettings;
import org.eclipse.lsp4j.debug.ExceptionBreakpointsFilter;
import org.jdom.Element;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JEditorPane;
import javax.swing.JLabel;
import javax.swing.ListCellRenderer;
import javax.swing.text.BadLocationException;
import java.awt.Component;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * The DAP run configurations which an LSP4IJ before 0.31.0 stored with a copy of their debug adapter are migrated once
 * (#2556): a copy which equals the debug adapter is dropped, one which differs becomes a debug adapter of the settings,
 * which the run configuration then refers to, and so does the command of a run configuration without a debug adapter.
 * Those of plugins, those whose debug adapter is a plugin's, and the shared ones are left as they are, and the editor
 * of a shared one, or of one without a debug adapter, converts it on request.
 */
public class DAPRunConfigurationMigrationTest extends BasePlatformTestCase {

    private static final String SERVER_ID = "5c1e2bd2-6f5e-4bb4-9e83-0b1e1d6d6a10";
    private static final String SERVER_NAME = "VSCode JS Debug";
    private static final String COMMAND = "node $USER_HOME$/.lsp4ij/dap/js-debug/src/dapDebugServer.js ${port} 127.0.0.1";
    private static final String OTHER_COMMAND = "node $USER_HOME$/.lsp4ij/dap/js-debug-1.100/src/dapDebugServer.js ${port}";
    private static final String READY_PATTERN = "Debug server listening at (.*):([0-9]+)";
    private static final String URL = "https://github.com/microsoft/vscode-js-debug";
    private static final String INSTALLER = "{\"name\": \"VSCode JS Debug\"}";
    private static final String LAUNCH = """
            {"type": "pwa-node", "request": "launch", "program": "${file}"}""";
    private static final String ATTACH = """
            {"type": "pwa-node", "request": "attach", "port": 9229}""";
    private static final String FILE = "/project/src/index.js";

    private static final String FIXTURE = "/dap/run-configuration-0.30.3.xml";

    private Set<String> debugAdaptersBefore;
    private UserDefinedDebugAdapterServerDefinition server;
    private final List<RunnerAndConfigurationSettings> added = new ArrayList<>();

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        debugAdaptersBefore = DebugAdapterManager.getInstance().getDebugAdapterServers().stream()
                .map(DebugAdapterServerDefinition::getId)
                .collect(Collectors.toSet());
        server = new UserDefinedDebugAdapterServerDefinition(SERVER_ID, SERVER_NAME, COMMAND,
                new ArrayList<>(List.of(languageMapping())),
                new ArrayList<>(List.of(fileTypeMapping(), patternMapping())));
        server.setUserEnvironmentVariables(Map.of("NODE_OPTIONS", "--max-old-space-size=4096"));
        server.setDebugServerReadyPattern(READY_PATTERN);
        server.setUrl(URL);
        server.setInstallerConfiguration(INSTALLER);
        server.setLaunchConfigurations(List.of(
                new LaunchConfiguration("launch_js", "Launch JavaScript file", LAUNCH, DebugMode.LAUNCH),
                new LaunchConfiguration("attach_js", "Attach to Node.js", ATTACH, DebugMode.ATTACH)));
        server.setAttachAddress("localhost");
        server.setAttachPort("$port");
        DebugAdapterManager.getInstance().addDebugAdapterServerWithoutNotification(server);
    }

    @Override
    protected void tearDown() throws Exception {
        try {
            // A migration which a test started is over, and doesn't migrate the run configurations of the next tests,
            // which share the project
            DAPRunConfigurationMigration.getInstance(getProject()).reset();
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue();
            var runManager = RunManager.getInstance(getProject());
            added.forEach(runManager::removeConfiguration);
            // The debug adapters of the test, and those which the migrations created
            DebugAdapterManager.getInstance().getDebugAdapterServers().stream()
                    .filter(debugAdapter -> !debugAdaptersBefore.contains(debugAdapter.getId()))
                    .toList()
                    .forEach(DebugAdapterManager.getInstance()::removeDebugAdapterServer);
        } catch (Throwable e) {
            addSuppressedException(e);
        } finally {
            super.tearDown();
        }
    }

    // A copy which equals its debug adapter

    public void testACopyWhichEqualsItsDebugAdapterIsDropped() {
        var settings = createSettings("index.js");
        var configuration = copyOfServer(settings);
        // As the storage of the workspace expands the path macros of the command which it reads
        String expanded = PathMacroManager.getInstance(getProject()).expandPath(COMMAND);
        assertFalse("the command has the path of the user's home: " + expanded, expanded.contains("$USER_HOME$"));
        configuration.setCommand(expanded);

        assertEmpty(migrate(settings));

        // The debug configuration of its debug mode only (#2559)
        assertEquals(Set.of("format", "serverId", "lastKnownServerName", "file", "launchConfigurationId"),
                optionNames(store(configuration)));
        assertEmpty("no environment variables", envs(store(configuration)));
        assertEquals(SERVER_ID, configuration.getServerId());
        assertEquals(EnumSet.noneOf(DebugAdapterField.class), configuration.getOwnDebugAdapterFields());
        assertEquals(SERVER_ID + " is the only debug adapter of the test", 1, createdDebugAdapters().size());
    }

    public void testANameUrlOrInstallerOfItsOwnAloneDropsTheCopy() {
        var settings = createSettings("index.js");
        var configuration = copyOfServer(settings);
        configuration.setServerName("My JS Debug");
        configuration.setServerUrl("https://example.org/other");
        configuration.getOptions().setOwnInstallerConfiguration("{\"name\": \"other\"}");

        assertEmpty(migrate(settings));

        assertEquals(SERVER_ID, configuration.getServerId());
        assertEquals(EnumSet.noneOf(DebugAdapterField.class), configuration.getOwnDebugAdapterFields());
        assertEquals(1, createdDebugAdapters().size());
    }

    // A copy which differs from its debug adapter

    public void testACopyWhichDiffersRefersToACopyOfItsDebugAdapterWithItsValues() {
        var settings = createSettings("index.js");
        var configuration = copyOfServer(settings);
        configuration.setCommand(OTHER_COMMAND);
        configuration.setEnvData(EnvironmentVariablesData.create(Map.of("DEBUG", "1"), false));
        configuration.setDebugServerWaitStrategy(DebugServerWaitStrategy.TIMEOUT);
        configuration.setConnectTimeout(2000);
        configuration.setDebugServerReadyPattern("");
        configuration.setServerMappings(List.of(patternMapping()));
        // A debug adapter of that name is there already
        var sameName = new UserDefinedDebugAdapterServerDefinition("same-name", SERVER_NAME + " (index.js)", "",
                List.of(), List.of());
        DebugAdapterManager.getInstance().addDebugAdapterServerWithoutNotification(sameName);

        var created = migrate(settings);

        var copy = assertOneCreated(created, SERVER_NAME + " (index.js) (2)", "index.js");
        assertEquals(copy.getId(), configuration.getServerId());
        assertEquals(EnumSet.noneOf(DebugAdapterField.class), configuration.getOwnDebugAdapterFields());
        // The debug configuration of its debug mode only (#2559)
        assertEquals(Set.of("format", "serverId", "lastKnownServerName", "file", "launchConfigurationId"),
                optionNames(store(configuration)));
        // The values of the run configuration
        assertEquals(OTHER_COMMAND, copy.getCommandLine());
        assertEquals(Map.of("DEBUG", "1"), copy.getUserEnvironmentVariables());
        assertFalse(copy.isIncludeSystemEnvironmentVariables());
        assertEquals(2000, copy.getConnectTimeout());
        assertEquals("", copy.getDebugServerReadyPattern());
        // The mappings which the run used: its own, and those of its debug adapter, which its own add to
        assertEquals(List.of(languageMapping()), copy.getLanguageMappings());
        assertEquals(List.of(fileTypeMapping(), patternMapping()), copy.getFileTypeMappings());
        // The others of its debug adapter
        assertEquals(URL, copy.getUrl());
        assertEquals(INSTALLER, copy.getInstallerConfiguration());
        assertEquals("localhost", copy.getAttachAddress());
        assertEquals("$port", copy.getAttachPort());
        assertEquals(List.of("launch_js", "attach_js"),
                copy.getLaunchConfigurations().stream().map(LaunchConfiguration::getId).toList());
        assertEquals(List.of(LAUNCH, ATTACH),
                copy.getLaunchConfigurations().stream().map(LaunchConfiguration::getContent).toList());
        assertNotSame("a copy of the debug configurations", server.getLaunchConfigurations().get(0),
                copy.getLaunchConfigurations().get(0));
        // In the settings, which store it
        var stored = UserDefinedDebugAdapterServerSettings.getInstance().getSettings(copy.getId());
        assertNotNull("the settings store the copy", stored);
        assertEquals(OTHER_COMMAND, stored.getCommandLine());
        assertEquals(List.of(languageMapping(), fileTypeMapping(), patternMapping()), stored.getMappings());
        // Its debug adapter stays as it was
        assertEquals(COMMAND, server.getCommandLine());
    }

    public void testRunConfigurationsWithTheSameCopyUseTheSameDebugAdapter() {
        var first = createSettings("first.js");
        copyOfServer(first).setCommand(OTHER_COMMAND);
        var second = createSettings("second.js");
        copyOfServer(second).setCommand(OTHER_COMMAND);

        var created = migrate(first, second);

        var copy = assertOneCreated(created, SERVER_NAME + " (first.js)", "first.js", "second.js");
        assertEquals(copy.getId(), configuration(first).getServerId());
        assertEquals(copy.getId(), configuration(second).getServerId());

        // And a later one too, which creates nothing
        var third = createSettings("third.js");
        copyOfServer(third).setCommand(OTHER_COMMAND);
        assertEmpty(migrate(third));
        assertEquals(copy.getId(), configuration(third).getServerId());
    }

    // Without a debug adapter

    public void testACommandWithoutADebugAdapterGetsADebugAdapterMadeFromItsValues() {
        var settings = createSettings("main.txt");
        var configuration = configuration(settings);
        configuration.setCommand(COMMAND);
        configuration.setServerName(SERVER_NAME);
        configuration.setServerUrl(URL);
        configuration.getOptions().setOwnInstallerConfiguration(INSTALLER);
        configuration.setServerMappings(List.of(languageMapping(), fileTypeMapping(), patternMapping()));
        configuration.setDebugServerWaitStrategy(DebugServerWaitStrategy.TRACE);
        configuration.setDebugServerReadyPattern(READY_PATTERN);
        // Its own DAP parameters, with no id, and those of an attach, with the id of the default attach configuration,
        // which an LSP4IJ before 0.31.0 stored too
        configuration.setLaunchConfiguration(LAUNCH);
        configuration.setAttachConfigurationId("default_attach");
        configuration.setAttachConfiguration(ATTACH);
        configuration.setFile(FILE);

        var created = migrate(settings);

        var debugAdapter = assertOneCreated(created, SERVER_NAME + " (2)", "main.txt");
        assertEquals(debugAdapter.getId(), configuration.getServerId());
        assertEquals(COMMAND, debugAdapter.getCommandLine());
        assertEquals(URL, debugAdapter.getUrl());
        assertNull("not its own installer, which a run without a debug adapter never ran",
                debugAdapter.getInstallerConfiguration());
        assertEquals(DebugServerWaitStrategy.TRACE, debugAdapter.getDebugServerWaitStrategy());
        assertEquals(READY_PATTERN, debugAdapter.getDebugServerReadyPattern());
        assertTrue(debugAdapter.isIncludeSystemEnvironmentVariables());
        // Split as the settings page splits them
        assertEquals(List.of(languageMapping()), debugAdapter.getLanguageMappings());
        assertEquals(List.of(fileTypeMapping(), patternMapping()), debugAdapter.getFileTypeMappings());
        // Its DAP parameters of its debug mode, which the run sent, are the debug configuration of the debug adapter,
        // which it refers to: those of the other debug mode, which it never sent, are dropped (#2559)
        assertEquals(List.of("launch"),
                debugAdapter.getLaunchConfigurations().stream().map(LaunchConfiguration::getId).toList());
        assertEquals(List.of(LAUNCH),
                debugAdapter.getLaunchConfigurations().stream().map(LaunchConfiguration::getContent).toList());
        assertEquals("pwa-node has no name: the run configuration's", "main.txt",
                debugAdapter.getLaunchConfigurations().get(0).getName());
        assertEquals("launch", configuration.getDebugConfigurationId());
        assertEquals("", configuration.getOptions().getOwnDapParameters());
        assertEquals(LAUNCH, configuration.getDapParameters());
        assertEquals(Set.of("format", "serverId", "lastKnownServerName", "file", "launchConfigurationId"),
                optionNames(store(configuration)));
    }

    public void testAMissingUserDefinedDebugAdapterIsMadeAgainFromTheCommand() {
        var settings = createSettings("index.js");
        var configuration = configuration(settings);
        String missingId = "0b4f5c8e-1d2a-4e3b-9c7d-6a5f4e3d2c1b";
        configuration.setServerId(missingId);
        configuration.setCommand(OTHER_COMMAND);

        var created = migrate(settings);

        var debugAdapter = assertOneCreated(created, "index.js", "index.js");
        assertEquals(debugAdapter.getId(), configuration.getServerId());
        assertFalse(missingId.equals(debugAdapter.getId()));
        assertEquals(OTHER_COMMAND, debugAdapter.getCommandLine());
    }

    public void testAMissingDebugAdapterOfAPluginIsKeptWithTheOwnValues() {
        var settings = createSettings("index.js");
        var configuration = configuration(settings);
        configuration.setServerId("com.example.plugin.debugAdapter");
        configuration.setCommand(OTHER_COMMAND);
        String before = JDOMUtil.write(store(configuration));

        assertEmpty(migrate(settings));

        assertKeptAsACopy(before, configuration);
    }

    public void testWithoutACommandARunConfigurationWithoutADebugAdapterIsKept() {
        var settings = createSettings("index.js");
        var configuration = configuration(settings);
        configuration.setServerName(SERVER_NAME);
        String before = JDOMUtil.write(store(configuration));

        assertEmpty(migrate(settings));

        assertKeptAsACopy(before, configuration);
    }

    // Left as they are

    public void testTheOwnValuesOverADebugAdapterOfAPluginAreKept() {
        var pluginServer = new PluginDebugAdapter();
        DebugAdapterManager.getInstance().addDebugAdapterServerWithoutNotification(pluginServer);
        var settings = createSettings("index.js");
        var configuration = configuration(settings);
        configuration.setServerId(pluginServer.getId());
        // As a preset of the plugin sets it
        configuration.setCommand(OTHER_COMMAND);
        String before = JDOMUtil.write(store(configuration));

        assertEmpty(migrate(settings));

        assertKeptAsACopy(before, configuration);
    }

    public void testASharedRunConfigurationIsKept() {
        var settings = createSettings("index.js");
        copyOfServer(settings).setCommand(OTHER_COMMAND);
        settings.storeInDotIdeaFolder();
        String before = JDOMUtil.write(store(configuration(settings)));

        assertEmpty(migrate(settings));

        assertEquals(before, JDOMUtil.write(store(configuration(settings))));
    }

    public void testARunConfigurationOfAPluginIsKept() {
        var factory = DAPConfigurationType.getInstance().getConfigurationFactories()[0];
        var subclass = new PluginRunConfiguration(getProject(), factory);
        copyOf(subclass).setCommand(OTHER_COMMAND);
        var ofPluginType = (DAPRunConfiguration) new PluginConfigurationType().getConfigurationFactories()[0]
                .createTemplateConfiguration(getProject());
        copyOf(ofPluginType).setCommand(OTHER_COMMAND);
        var runManager = RunManager.getInstance(getProject());
        String subclassBefore = JDOMUtil.write(store(subclass));
        String ofPluginTypeBefore = JDOMUtil.write(store(ofPluginType));

        assertEmpty(migrate(runManager.createConfiguration(subclass, factory),
                runManager.createConfiguration(ofPluginType, ofPluginType.getFactory())));

        assertEquals(subclassBefore, JDOMUtil.write(store(subclass)));
        assertEquals(ofPluginTypeBefore, JDOMUtil.write(store(ofPluginType)));
    }

    public void testASecondMigrationChangesNothing() {
        var settings = createSettings("index.js");
        copyOfServer(settings).setCommand(OTHER_COMMAND);
        var other = createSettings("other.js");
        copyOfServer(other);
        assertSize(1, migrate(settings, other));
        String before = JDOMUtil.write(store(configuration(settings)));
        String otherBefore = JDOMUtil.write(store(configuration(other)));
        int debugAdapters = DebugAdapterManager.getInstance().getDebugAdapterServers().size();

        assertEmpty(migrate(settings, other));

        assertEquals(before, JDOMUtil.write(store(configuration(settings))));
        assertEquals(otherBefore, JDOMUtil.write(store(configuration(other))));
        assertEquals(debugAdapters, DebugAdapterManager.getInstance().getDebugAdapterServers().size());
    }

    // DAP parameters, address and port of an attach

    public void testDapParametersWhichAreTheSameJsonAreDroppedAndOthersKept() {
        var settings = createSettings("index.js");
        var configuration = copyOfServer(settings);
        // The same members in another order and layout
        configuration.setDapParameters("""
                {
                  "program": "${file}",
                  "request": "launch",
                  "type": "pwa-node"
                }""");
        var attachSettings = createSettings("attach.js");
        var attachConfiguration = copyOfServer(attachSettings);
        attachConfiguration.setDebugMode(DebugMode.ATTACH);
        String attach = """
                {"type": "pwa-node", "request": "attach", "port": 9230}""";
        attachConfiguration.setDapParameters(attach);

        migrate(settings, attachSettings);

        assertEquals("", configuration.getOptions().getOwnDapParameters());
        assertEquals(attach, attachConfiguration.getOptions().getOwnDapParameters());
    }

    public void testDapParametersWhichAreNotJsonAreComparedAsText() {
        assertTrue(DAPRunConfigurationMigration.isSameJson("{ not json\n }", "{ not  json }"));
        assertFalse(DAPRunConfigurationMigration.isSameJson("{ not json }", "{ not json, really }"));
        assertTrue(DAPRunConfigurationMigration.isSameJson("{\"port\": 9229}", "{\"port\":9229.0}"));
    }

    public void testANumberWhichABigDecimalCannotHoldIsComparedAsItIsWritten() {
        assertTrue(DAPRunConfigurationMigration.isSameJson("{\"n\": 1e2147483648}", "{\"n\":1e2147483648}"));
        assertFalse(DAPRunConfigurationMigration.isSameJson("{\"n\": 1e2147483648}", "{\"n\": 1}"));
    }

    public void testAnAddressAndPortOfAnAttachWhichAreThoseOfTheDebugAdapterAreDropped() {
        var settings = createSettings("index.js");
        var configuration = copyOfServer(settings);
        configuration.setAttachAddress("localhost");
        configuration.setAttachPort("9230");

        migrate(settings);

        assertEquals("", configuration.getOptions().getOwnAttachAddress());
        assertEquals("9230", configuration.getOptions().getOwnAttachPort());
    }

    // A run configuration of LSP4IJ 0.30.3

    public void testARunConfigurationOf0303WhoseCopyEqualsItsDebugAdapterKeepsOnlyItsDebugSession() throws Exception {
        server.setLaunchConfigurations(List.of(
                new LaunchConfiguration("launch_js", "Launch JavaScript file", """
                        {"type": "pwa-node", "name": "Launch JavaScript file", "request": "launch",
                         "program": "${file}", "cwd": "${workspaceFolder}"}""", DebugMode.LAUNCH),
                new LaunchConfiguration("attach_js", "Attach to Node.js", """
                        {"type": "pwa-node", "name": "Attach to Node.js", "request": "attach", "port": 9229}""",
                        DebugMode.ATTACH)));
        server.setInstallerConfiguration("{\"name\": \"VSCode JS Debug\"}");
        var settings = addToRunManager(load());
        var notifications = collectNotifications();

        assertEmpty(migrate(settings));

        // As the workspace stores it at its next save
        Element stored = storedByRunManager("index.js");
        // The debug configuration of its debug mode only (#2559)
        assertEquals(Set.of("format", "serverId", "lastKnownServerName", "file", "workingDirectory",
                "launchConfigurationId", "serverTrace"), optionNames(stored));
        assertEmpty("no environment variables", envs(stored));
        assertEquals(SERVER_ID, configuration(settings).getServerId());
        assertEmpty("nothing created, nothing to tell", notifications);
    }

    public void testARunConfigurationOf0303WhoseDebugAdapterChangedSinceRefersToACopy() throws Exception {
        // An installer updated the command of the debug adapter since
        server.setCommandLine(OTHER_COMMAND);
        var settings = addToRunManager(load());
        var notifications = collectNotifications();

        var created = migrate(settings);

        var copy = assertOneCreated(created, SERVER_NAME + " (index.js)", "index.js");
        assertEquals(COMMAND, copy.getCommandLine());
        Element stored = storedByRunManager("index.js");
        assertEquals(copy.getId(), stored.getChildren("option").stream()
                .filter(option -> "serverId".equals(option.getAttributeValue("name")))
                .map(option -> option.getAttributeValue("value"))
                .findFirst()
                .orElse(null));
        // Its DAP parameters differ from those of the debug configuration of the copy: they stay its own, those of its
        // debug mode only, which the run sent (#2559)
        assertContainsElements(optionNames(stored), "launchConfiguration");
        assertDoesntContain(optionNames(stored), "attachConfigurationId", "attachConfiguration");
        assertDoesntContain(optionNames(stored), "command", "serverMappings", "serverName", "serverUrl",
                "debugServerWaitStrategy", "debugServerReadyPattern", "installerConfiguration", "attachAddress",
                "attachPort");
        assertEmpty("no environment variables", envs(stored));
        assertSize(1, notifications);
    }

    // The notification

    public void testOneNotificationListsTheCreatedDebugAdapters() {
        var notifications = collectNotifications();
        var copied = createSettings("first.js");
        copyOfServer(copied).setCommand(OTHER_COMMAND);
        var sameCopy = createSettings("second.js");
        copyOfServer(sameCopy).setCommand(OTHER_COMMAND);
        var withoutDebugAdapter = createSettings("main.py");
        configuration(withoutDebugAdapter).setCommand("python -m debugpy.adapter");
        var equal = createSettings("equal.js");
        copyOfServer(equal);

        migrate(copied, sameCopy, withoutDebugAdapter, equal);

        assertSize(1, notifications);
        var notification = notifications.get(0);
        assertEquals(DAPBundle.message("dap.migration.notification.title"), notification.getTitle());
        assertEquals(DAPBundle.message("dap.migration.notification.content",
                DAPBundle.message("dap.migration.notification.created",
                        DAPBundle.message("dap.migration.notification.item", SERVER_NAME + " (first.js)",
                                NlsMessages.formatAndList(List.of("first.js", "second.js")))
                                + DAPBundle.message("dap.migration.notification.item", "main.py", "main.py"))),
                notification.getContent());
        assertEquals(NotificationType.INFORMATION, notification.getType());
        assertEquals(List.of(DAPBundle.message("dap.migration.notification.open")),
                notification.getActions().stream().map(action -> action.getTemplateText()).toList());
    }

    public void testNoNotificationWhenNothingIsCreated() {
        var notifications = collectNotifications();
        var equal = createSettings("equal.js");
        copyOfServer(equal);

        migrate(equal);

        assertEmpty(notifications);
    }

    // When the migration runs

    public void testTheTemplateAndTheRunConfigurationsOfTheProjectAreMigratedOnceItIsOpen() throws Exception {
        var runManager = RunManager.getInstance(getProject());
        var factory = DAPConfigurationType.getInstance().getConfigurationFactories()[0];
        var template = (DAPRunConfiguration) runManager.getConfigurationTemplate(factory).getConfiguration();
        try {
            // A copy which equals its debug adapter, as an older LSP4IJ stored it
            copyOf(template);
            template.getOptions().setCopyOfDebugAdapter();
            var settings = addToRunManager(createSettings("index.js"));
            copyOfServer(settings).setCommand(OTHER_COMMAND);

            DAPRunConfigurationMigration.getInstance(getProject()).migrateAllLater();

            PlatformTestUtil.waitWithEventsDispatching("the template must be migrated",
                    () -> template.getOwnDebugAdapterFields().isEmpty(), 10);
            PlatformTestUtil.waitWithEventsDispatching("the run configuration must be migrated",
                    () -> configuration(settings).getOwnDebugAdapterFields().isEmpty(), 10);
            assertEquals(SERVER_ID, template.getServerId());
            assertFalse("it refers to a copy", SERVER_ID.equals(configuration(settings).getServerId()));
        } finally {
            // As a template which no test changed, which the run configurations of the next tests are made from
            ((DAPRunConfiguration) factory.createTemplateConfiguration(getProject())).copyTo(template);
        }
    }

    public void testARunConfigurationAddedLaterIsMigrated() {
        // The migration of the run configurations of the project, once it is open, is over
        var before = addToRunManager(createSettings("before.js"));
        copyOfServer(before);
        DAPRunConfigurationMigration.getInstance(getProject()).migrateAllLater();
        PlatformTestUtil.waitWithEventsDispatching("the run configurations of the project must be migrated",
                () -> configuration(before).getOwnDebugAdapterFields().isEmpty(), 10);
        var settings = createSettings("index.js");
        copyOfServer(settings).setCommand(OTHER_COMMAND);

        addToRunManager(settings);

        PlatformTestUtil.waitWithEventsDispatching("the run configuration which was added must be migrated",
                () -> configuration(settings).getOwnDebugAdapterFields().isEmpty(), 10);
        var debugAdapter = DebugAdapterManager.getInstance().getDebugAdapterServerById(
                configuration(settings).getServerId());
        assertNotNull(debugAdapter);
        assertEquals(SERVER_NAME + " (index.js)", debugAdapter.getDisplayName());
    }

    // The debug configuration of the debug mode, stored once (#2559)

    public void testAConvertedCopyKeepsTheDebugConfigurationOfItsDebugModeOnly() {
        var settings = createSettings("index.js");
        var configuration = copyOfServer(settings);
        configuration.setDebugMode(DebugMode.ATTACH);
        configuration.setAttachConfiguration("{\"type\": \"pwa-node\", \"request\": \"attach\", \"port\": 9230}");
        configuration.setLaunchConfiguration("{\"type\": \"pwa-node\", \"request\": \"launch\", \"own\": true}");

        migrate(settings);

        assertTheCopyIsDropped(configuration);
        assertEquals("attach_js", configuration.getDebugConfigurationId());
        assertEquals("{\"type\": \"pwa-node\", \"request\": \"attach\", \"port\": 9230}",
                configuration.getOptions().getOwnDapParameters());
        assertEquals("", configuration.getOptions().getDebugConfigurationId(DebugMode.LAUNCH));
        assertEquals("", configuration.getOptions().getOwnDapParameters(DebugMode.LAUNCH));
        assertFalse(configuration.getOptions().mayStoreBothDebugConfigurations());
    }

    public void testAnEqualDebugAdapterWithOtherDebugConfigurationsOfTheOtherDebugModeIsUsed() {
        // The same command, environment, wait and mappings, and the same attach configuration, which an attach sends:
        // its launch configuration, which the attach never sent, doesn't keep it from being used
        var equal = equalDebugAdapter("other-launch", "Other launch");
        equal.setLaunchConfigurations(List.of(
                new LaunchConfiguration("launch_js", "Launch JavaScript file", LAUNCH.replace("${file}", "main.js"),
                        DebugMode.LAUNCH),
                new LaunchConfiguration("attach_js", "Attach to Node.js", ATTACH, DebugMode.ATTACH)));
        var settings = createSettings("index.js");
        var configuration = copyOfServer(settings);
        configuration.setDebugMode(DebugMode.ATTACH);
        configuration.setCommand(OTHER_COMMAND);

        var result = migrateAll(settings);

        assertEmpty("no debug adapter is created", result.created().keySet());
        assertEquals(List.of("index.js"), result.reused().get(equal));
        assertEquals(equal.getId(), configuration.getServerId());
        assertEquals("", configuration.getOptions().getDebugConfigurationId(DebugMode.LAUNCH));
    }

    public void testARunConfigurationOfADevelopmentBuildKeepsTheDebugConfigurationOfItsDebugModeOnly() {
        // As a development build of 0.31.0 stored it: it refers to its debug adapter, with own values on purpose,
        // which stay, and with the debug configurations of both debug modes
        var settings = createNewSettings("index.js");
        var configuration = configuration(settings);
        configuration.getOptions().setStoredByADevelopmentBuild();
        configuration.setServerId(SERVER_ID);
        configuration.setCommand(COMMAND);
        configuration.setLaunchConfigurationId("launch_js");
        configuration.setLaunchConfiguration("{\"request\": \"launch\", \"own\": true}");
        configuration.setAttachConfigurationId("attach_js");
        configuration.setAttachConfiguration("{\"request\": \"attach\", \"own\": true}");
        var notifications = collectNotifications();

        assertEmpty(migrate(settings));

        assertEquals("launch_js", configuration.getDebugConfigurationId());
        assertEquals("{\"request\": \"launch\", \"own\": true}", configuration.getDapParameters());
        assertEquals("", configuration.getOptions().getDebugConfigurationId(DebugMode.ATTACH));
        assertEquals("", configuration.getOptions().getOwnDapParameters(DebugMode.ATTACH));
        assertFalse(configuration.getOptions().mayStoreBothDebugConfigurations());
        assertEquals("its own values stay", EnumSet.of(DebugAdapterField.COMMAND),
                configuration.getOwnDebugAdapterFields());
        assertEmpty("nothing to tell", notifications);
    }

    public void testASharedRunConfigurationKeepsBothDebugConfigurations() {
        // Others may use the file with an earlier LSP4IJ
        var settings = createNewSettings("index.js");
        var configuration = configuration(settings);
        configuration.getOptions().setStoredByADevelopmentBuild();
        configuration.setServerId(SERVER_ID);
        configuration.setLaunchConfigurationId("launch_js");
        configuration.setAttachConfigurationId("attach_js");
        settings.storeInDotIdeaFolder();
        String before = JDOMUtil.write(store(configuration));

        assertEmpty(migrate(settings));

        assertEquals(before, JDOMUtil.write(store(configuration)));
        // It runs with the one of its debug mode
        assertEquals("launch_js", configuration.getDebugConfigurationId());
    }

    public void testACopyWhichIsLeftAsItIsKeepsBothDebugConfigurations() {
        var pluginServer = new PluginDebugAdapter();
        DebugAdapterManager.getInstance().addDebugAdapterServerWithoutNotification(pluginServer);
        var settings = createSettings("index.js");
        var configuration = configuration(settings);
        configuration.setServerId(pluginServer.getId());
        configuration.setCommand(OTHER_COMMAND);
        configuration.setLaunchConfigurationId("plugin_launch");
        configuration.setAttachConfigurationId("plugin_attach");
        String before = JDOMUtil.write(store(configuration));

        assertEmpty(migrate(settings));

        assertKeptAsACopy(before, configuration);
    }

    // The editor

    public void testTheEditorOfASharedRunConfigurationSaysWhyAndConvertsIt() throws Exception {
        var settings = createSettings("index.js");
        var configuration = configuration(settings);
        configuration.setServerId(SERVER_ID);
        configuration.setFile(FILE);
        configuration.setLaunchConfigurationId("launch_js");
        configuration.setAttachConfigurationId("attach_js");
        configuration.setCommand(OTHER_COMMAND);
        settings.storeInDotIdeaFolder();
        addToRunManager(settings);
        var editor = createEditor();

        editor.resetFrom(configuration);

        assertEquals(normalize(DAPBundle.message("dap.settings.editor.override.hint.shared",
                DAPBundle.message("dap.settings.editor.override.hint",
                        DAPBundle.message("dap.settings.editor.override.command")))), hintText(editor));
        assertTrue(link(editor, "dap.settings.editor.override.use").isVisible());

        link(editor, "dap.settings.editor.override.convert").doClick();
        editor.applyTo(configuration);

        var copy = DebugAdapterManager.getInstance().getDebugAdapterServerById(configuration.getServerId());
        assertInstanceOf(copy, UserDefinedDebugAdapterServerDefinition.class);
        assertEquals(SERVER_NAME + " (index.js)", copy.getDisplayName());
        assertEquals(OTHER_COMMAND, ((UserDefinedDebugAdapterServerDefinition) copy).getCommandLine());
        assertEquals(SERVER_NAME + " (index.js)", selectedDebugAdapter(editor));
        assertEquals(EnumSet.noneOf(DebugAdapterField.class), configuration.getOwnDebugAdapterFields());
        // Converted, it keeps the debug configuration of its debug mode only (#2559)
        assertEquals(Set.of("format", "serverId", "lastKnownServerName", "file", "launchConfigurationId"),
                optionNames(store(configuration)));
    }

    public void testTheEditorOfARunConfigurationWithoutADebugAdapterConvertsIt() throws Exception {
        var settings = createSettings("main.py");
        var configuration = configuration(settings);
        configuration.setCommand("python -m debugpy.adapter");
        configuration.setDapParameters("{\"request\": \"launch\", \"name\": \"Python file\"}");
        var editor = createEditor();

        editor.resetFrom(configuration);

        assertEquals(normalize(DAPBundle.message("dap.settings.editor.override.hint.noDebugAdapter",
                DAPBundle.message("dap.settings.editor.override.command"))), hintText(editor));
        link(editor, "dap.settings.editor.override.convert").doClick();
        editor.applyTo(configuration);

        var created = DebugAdapterManager.getInstance().getDebugAdapterServerById(configuration.getServerId());
        assertInstanceOf(created, UserDefinedDebugAdapterServerDefinition.class);
        assertEquals("main.py", created.getDisplayName());
        assertEquals("python -m debugpy.adapter", ((UserDefinedDebugAdapterServerDefinition) created).getCommandLine());
        assertEquals("Python file",
                ((UserDefinedDebugAdapterServerDefinition) created).getLaunchConfigurations().get(0).getName());
        assertEquals("launch", configuration.getDebugConfigurationId());
        assertEquals("", configuration.getOptions().getOwnDapParameters());
        assertEquals(EnumSet.noneOf(DebugAdapterField.class), configuration.getOwnDebugAdapterFields());
    }

    public void testTheEditorOffersNoConversionOverADebugAdapterOfAPlugin() throws Exception {
        var pluginServer = new PluginDebugAdapter();
        DebugAdapterManager.getInstance().addDebugAdapterServerWithoutNotification(pluginServer);
        var settings = createSettings("index.js");
        var configuration = configuration(settings);
        configuration.setServerId(pluginServer.getId());
        configuration.setCommand(OTHER_COMMAND);
        var editor = createEditor();

        editor.resetFrom(configuration);

        assertEquals(normalize(DAPBundle.message("dap.settings.editor.override.hint",
                DAPBundle.message("dap.settings.editor.override.command"))), hintText(editor));
        assertFalse(link(editor, "dap.settings.editor.override.convert").isVisible());
        assertTrue(link(editor, "dap.settings.editor.override.use").isVisible());
    }

    public void testTheEditorConvertsARunConfigurationOfADebugAdapterOfAPluginWhichIsNotInstalled() throws Exception {
        // The migration leaves it as it is, as the plugin may come back: the user asks for it
        var settings = createSettings("index.js");
        var configuration = configuration(settings);
        configuration.setServerId("com.example.plugin.debugAdapter");
        configuration.setCommand(OTHER_COMMAND);
        var editor = createEditor();
        editor.resetFrom(configuration);

        link(editor, "dap.settings.editor.override.convert").doClick();
        editor.applyTo(configuration);

        var created = DebugAdapterManager.getInstance().getDebugAdapterServerById(configuration.getServerId());
        assertInstanceOf(created, UserDefinedDebugAdapterServerDefinition.class);
        assertEquals(OTHER_COMMAND, ((UserDefinedDebugAdapterServerDefinition) created).getCommandLine());
        assertEquals(EnumSet.noneOf(DebugAdapterField.class), configuration.getOwnDebugAdapterFields());
    }

    public void testTheConvertLinkAddsTheDebugAdapterAtOnceWhichTheRunConfigurationUsesOnceApplied() throws Exception {
        var settings = createSettings("main.py");
        var configuration = configuration(settings);
        configuration.setCommand("python -m debugpy.adapter");
        var editor = createEditor();
        editor.resetFrom(configuration);
        assertEquals(DAPBundle.message("dap.settings.editor.override.convert.tooltip"),
                link(editor, "dap.settings.editor.override.convert").getToolTipText());

        link(editor, "dap.settings.editor.override.convert").doClick();

        // As New… does: in the settings at once, and the run configuration is the same until it is applied
        assertEquals(1, createdDebugAdapters().stream()
                .filter(debugAdapter -> debugAdapter.getDisplayName().equals("main.py"))
                .count());
        assertEquals(EnumSet.of(DebugAdapterField.COMMAND), configuration.getOwnDebugAdapterFields());
        assertFalse(configuration.getOptions().hasDebugAdapterId());
    }

    // One value at a time: each value which the run uses makes a debug adapter of its own

    public void testAnotherValueOfAnEnvironmentVariableMakesADebugAdapterOfItsOwn() {
        var settings = createSettings("index.js");
        copyOfServer(settings).setEnvData(EnvironmentVariablesData.create(
                Map.of("NODE_OPTIONS", "--max-old-space-size=8192"), true));

        var copy = assertOneCreated(migrate(settings), SERVER_NAME + " (index.js)", "index.js");

        assertEquals(Map.of("NODE_OPTIONS", "--max-old-space-size=8192"), copy.getUserEnvironmentVariables());
        assertTrue(copy.isIncludeSystemEnvironmentVariables());
    }

    public void testWithoutTheEnvironmentOfTheIdeMakesADebugAdapterOfItsOwn() {
        var settings = createSettings("index.js");
        copyOfServer(settings).setEnvData(EnvironmentVariablesData.create(
                Map.of("NODE_OPTIONS", "--max-old-space-size=4096"), false));

        var copy = assertOneCreated(migrate(settings), SERVER_NAME + " (index.js)", "index.js");

        assertFalse(copy.isIncludeSystemEnvironmentVariables());
    }

    public void testAConnectTimeoutMakesADebugAdapterOfItsOwn() {
        var settings = createSettings("index.js");
        var configuration = copyOfServer(settings);
        configuration.setDebugServerWaitStrategy(DebugServerWaitStrategy.TIMEOUT);
        configuration.setConnectTimeout(2000);

        var copy = assertOneCreated(migrate(settings), SERVER_NAME + " (index.js)", "index.js");

        assertEquals(2000, copy.getConnectTimeout());
        assertEquals("the pattern which TIMEOUT doesn't use isn't kept", "", copy.getDebugServerReadyPattern());
        assertEquals(DebugServerWaitStrategy.TIMEOUT, copy.getDebugServerWaitStrategy());
    }

    public void testAnotherReadyPatternMakesADebugAdapterOfItsOwn() {
        var settings = createSettings("index.js");
        copyOfServer(settings).setDebugServerReadyPattern("Listening on (.*):([0-9]+)");

        var copy = assertOneCreated(migrate(settings), SERVER_NAME + " (index.js)", "index.js");

        assertEquals("Listening on (.*):([0-9]+)", copy.getDebugServerReadyPattern());
        assertEquals(DebugServerWaitStrategy.TRACE, copy.getDebugServerWaitStrategy());
    }

    public void testOneMoreMappingMakesADebugAdapterOfItsOwn() {
        var settings = createSettings("index.js");
        var cjs = ServerMappingSettings.createFileNamePatternsMappingSettings(List.of("*.cjs"), null);
        copyOfServer(settings).setServerMappings(List.of(languageMapping(), fileTypeMapping(), patternMapping(), cjs));

        var copy = assertOneCreated(migrate(settings), SERVER_NAME + " (index.js)", "index.js");

        assertEquals(List.of(fileTypeMapping(), patternMapping(), cjs), copy.getFileTypeMappings());
    }

    public void testAMappingTwiceInACopyIsTheSameAsOnce() {
        // The run accepts the same files: a copy adds its mappings to those of its debug adapter
        var settings = createSettings("index.js");
        var configuration = copyOfServer(settings);
        configuration.setServerMappings(List.of(languageMapping(), fileTypeMapping(), patternMapping(),
                patternMapping()));

        assertEmpty(migrate(settings));

        assertTheCopyIsDropped(configuration);
    }

    // What the run doesn't use doesn't make a debug adapter of its own

    public void testTheMappingsInAnotherOrderAreTheSame() {
        var settings = createSettings("index.js");
        var configuration = copyOfServer(settings);
        configuration.setServerMappings(List.of(patternMapping(), fileTypeMapping(), languageMapping()));

        assertEmpty(migrate(settings));

        assertTheCopyIsDropped(configuration);
    }

    public void testTheCommandWithWhiteSpaceAroundItIsTheSame() {
        var settings = createSettings("index.js");
        var configuration = copyOfServer(settings);
        configuration.setCommand("  " + COMMAND + " ");

        assertEmpty(migrate(settings));

        assertTheCopyIsDropped(configuration);
    }

    public void testTheCommandWithTheDirectoryOfTheProjectExpandedIsTheSame() {
        server.setCommandLine("node $PROJECT_DIR$/dap/dapDebugServer.js ${port}");
        var settings = createSettings("index.js");
        var configuration = copyOfServer(settings);
        // As the storage of the workspace expands the path macros of the command which it reads
        String expanded = PathMacroManager.getInstance(getProject()).expandPath(server.getCommandLine());
        assertFalse("the command has the directory of the project: " + expanded, expanded.contains("$PROJECT_DIR$"));
        configuration.setCommand(expanded);

        assertEmpty(migrate(settings));

        assertTheCopyIsDropped(configuration);
    }

    public void testAReadyPatternLeftWithATimeoutIsNotUsed() {
        // As the editor of an older LSP4IJ stored all three values: TIMEOUT 0 doesn't use the pattern
        server.setConnectTimeout(0);
        server.setDebugServerReadyPattern("");
        var settings = createSettings("index.js");
        var configuration = copyOfServer(settings);
        configuration.setDebugServerWaitStrategy(DebugServerWaitStrategy.TIMEOUT);
        configuration.setConnectTimeout(0);
        configuration.setDebugServerReadyPattern(READY_PATTERN);

        assertEmpty(migrate(settings));

        assertTheCopyIsDropped(configuration);
    }

    public void testAMappingOfALanguageWhichIsNotRegisteredIsNotUsed() {
        var settings = createSettings("index.js");
        var configuration = copyOfServer(settings);
        configuration.setServerMappings(List.of(languageMapping(), fileTypeMapping(), patternMapping(),
                ServerMappingSettings.createLanguageMappingSettings("NoSuchLanguage2556", null)));

        assertEmpty(migrate(settings));

        assertTheCopyIsDropped(configuration);
    }

    // Another debug adapter of the settings with the same values

    public void testAnEqualDebugAdapterWithOtherDebugConfigurationsOrAttachIsNotUsed() {
        // The same command, environment, wait and mappings as the run configuration, but other DAP parameters for its
        // debug configuration, or another port to attach to
        var otherLaunch = equalDebugAdapter("other-launch", "Other launch");
        otherLaunch.setLaunchConfigurations(List.of(
                new LaunchConfiguration("launch_js", "Launch JavaScript file", LAUNCH.replace("${file}", "main.js"),
                        DebugMode.LAUNCH),
                new LaunchConfiguration("attach_js", "Attach to Node.js", ATTACH, DebugMode.ATTACH)));
        var otherPort = equalDebugAdapter("other-port", "Other port");
        otherPort.setAttachPort("9230");
        var settings = createSettings("index.js");
        var configuration = copyOfServer(settings);
        configuration.setCommand(OTHER_COMMAND);

        var copy = assertOneCreated(migrate(settings), SERVER_NAME + " (index.js)", "index.js");

        assertEquals(copy.getId(), configuration.getServerId());
    }

    public void testOfTwoEqualDebugAdaptersTheSameOneIsUsedEachTime() {
        // Added in another order than their names
        var second = equalDebugAdapter("equal-b", "B equal");
        var first = equalDebugAdapter("equal-a", "A equal");
        var settings = createSettings("index.js");
        var configuration = copyOfServer(settings);
        configuration.setCommand(OTHER_COMMAND);

        var result = migrateAll(settings);

        assertEmpty(result.created());
        assertEquals("the first one by its name", first.getId(), configuration.getServerId());
        assertEquals(Map.of(first, List.of("index.js")), result.reused());
        assertFalse(second.getId().equals(configuration.getServerId()));
    }

    public void testAnEqualDebugAdapterWithAnotherInstallerIsNotUsed() {
        // Its installer would check and install another debug adapter before each run
        equalDebugAdapter("other-installer", "Other installer").setInstallerConfiguration("{\"name\": \"Other\"}");
        var settings = createSettings("index.js");
        var configuration = copyOfServer(settings);
        configuration.setCommand(OTHER_COMMAND);

        var copy = assertOneCreated(migrate(settings), SERVER_NAME + " (index.js)", "index.js");

        assertEquals(copy.getId(), configuration.getServerId());
        assertEquals(INSTALLER, copy.getInstallerConfiguration());
    }

    // A copy runs with its environment and its wait also when they are the default ones

    public void testACopyWithoutAWaitWhoseDebugAdapterNowWaitsKeepsRunningWithoutOne() {
        var settings = createSettings("index.js");
        var configuration = copyOfServer(settings);
        // Copied when the debug adapter waited for nothing, which waits for a trace now
        configuration.setDebugServerWaitStrategy(DebugServerWaitStrategy.TIMEOUT);
        configuration.setDebugServerReadyPattern("");

        var copy = assertOneCreated(migrate(settings), SERVER_NAME + " (index.js)", "index.js");

        assertEquals(copy.getId(), configuration.getServerId());
        assertEquals(DebugServerWaitStrategy.TIMEOUT, copy.getDebugServerWaitStrategy());
        assertEquals(0, copy.getConnectTimeout());
        assertEquals(DebugServerWait.NONE, configuration.getOptions().resolveDebugServerWait());
    }

    public void testACopyWithoutEnvironmentVariablesWhoseDebugAdapterNowHasSomeKeepsRunningWithoutThem() {
        var settings = createSettings("index.js");
        var configuration = copyOfServer(settings);
        configuration.setEnvData(EnvironmentVariablesData.DEFAULT);

        var copy = assertOneCreated(migrate(settings), SERVER_NAME + " (index.js)", "index.js");

        assertEquals(copy.getId(), configuration.getServerId());
        assertEquals(Map.of(), copy.getUserEnvironmentVariables());
        assertEquals(EnvironmentVariablesData.DEFAULT, configuration.resolveEnvData());
    }

    public void testTheMappingsOfACopyAreItsOwnAndThoseOfItsDebugAdapter() {
        // Copied when the debug adapter had only its file name patterns, which has more mappings now: the run used
        // both, as its copy adds to those of its debug adapter
        var settings = createSettings("index.js");
        var configuration = copyOfServer(settings);
        configuration.setServerMappings(List.of(patternMapping()));

        assertEmpty(migrate(settings));

        assertTheCopyIsDropped(configuration);
    }

    public void testAMappingOfACopyWhichItsDebugAdapterHasNotIsKeptWithThoseOfTheDebugAdapter() {
        var settings = createSettings("index.js");
        var configuration = copyOfServer(settings);
        var own = ServerMappingSettings.createFileNamePatternsMappingSettings(List.of("*.cts"), null);
        configuration.setServerMappings(List.of(own));

        var copy = assertOneCreated(migrate(settings), SERVER_NAME + " (index.js)", "index.js");

        assertEquals(copy.getId(), configuration.getServerId());
        assertEquals(List.of(languageMapping()), copy.getLanguageMappings());
        assertEquals(List.of(fileTypeMapping(), patternMapping(), own), copy.getFileTypeMappings());
    }

    public void testACopyWithoutOwnValuesWhoseDebugAdapterHasEnvironmentVariablesKeepsRunningWithoutThem() {
        // As an older LSP4IJ stored it when the debug adapter had none: only its id
        var settings = createSettings("index.js");
        var configuration = configuration(settings);
        configuration.setServerId(SERVER_ID);
        assertEmpty(configuration.getOwnDebugAdapterFields());

        var copy = assertOneCreated(migrate(settings), SERVER_NAME + " (index.js)", "index.js");

        assertEquals(copy.getId(), configuration.getServerId());
        assertEquals(COMMAND, copy.getCommandLine());
        assertEquals(Map.of(), copy.getUserEnvironmentVariables());
        assertEquals(DebugServerWaitStrategy.TIMEOUT, copy.getDebugServerWaitStrategy());
        assertFalse(configuration.getOptions().isCopyOfDebugAdapter());
    }

    public void testTheExceptionFiltersOfARunConfigurationWithoutADebugAdapterGoToItsNewDebugAdapter() {
        // Stored under the name of the run configuration, the id of the descriptor of its debug sessions
        var filterSettings = UserDefinedDebugAdapterServerSettings.getInstance();
        var uncaught = new ExceptionBreakpointsFilter();
        uncaught.setFilter("uncaught");
        uncaught.setLabel("Uncaught Exceptions");
        uncaught.setDefault_(true);
        var filters = new UserDefinedDebugAdapterServerSettings.FilterItemSettings();
        filters.setExceptionBreakpointsFilters(List.of(uncaught));
        filters.setExceptionBreakpointsFilterConditions(new TreeMap<>(Map.of("uncaught", "error.code == 42")));
        filterSettings.setFilterSettings("filters.js", filters);
        String debugAdapterId = null;
        try {
            var settings = createSettings("filters.js");
            var configuration = configuration(settings);
            configuration.setCommand(OTHER_COMMAND);

            var debugAdapter = assertOneCreated(migrate(settings), "filters.js", "filters.js");
            debugAdapterId = debugAdapter.getId();

            var copied = filterSettings.getFilterSettings(debugAdapterId);
            assertNotNull("the sessions of the debug adapter find the filters", copied);
            assertEquals(List.of("uncaught"),
                    copied.getExceptionBreakpointsFilters().stream().map(ExceptionBreakpointsFilter::getFilter).toList());
            assertEquals(Map.of("uncaught", "error.code == 42"), copied.getExceptionBreakpointsFilterConditions());
            assertNotSame("a copy", uncaught, copied.getExceptionBreakpointsFilters().iterator().next());
            assertSame("a run configuration of the same name in another project has them too", filters,
                    filterSettings.getFilterSettings("filters.js"));
        } finally {
            filterSettings.removeSettings("filters.js");
            if (debugAdapterId != null) {
                filterSettings.removeSettings(debugAdapterId);
            }
        }
    }

    public void testAnEqualDebugAdapterWhoseInstallerHasItsTasksInAnotherOrderIsNotUsed() {
        // An installer runs the first task of each object: these two don't run the same tasks
        server.setInstallerConfiguration("{\"run\": {\"exec\": {}, \"download\": {}}}");
        equalDebugAdapter("other-order", "Other order")
                .setInstallerConfiguration("{\"run\": {\"download\": {}, \"exec\": {}}}");
        var settings = createSettings("index.js");
        var configuration = copyOfServer(settings);
        configuration.setCommand(OTHER_COMMAND);

        var copy = assertOneCreated(migrate(settings), SERVER_NAME + " (index.js)", "index.js");

        assertEquals(copy.getId(), configuration.getServerId());
    }

    // Only once

    public void testARunConfigurationOfThisLsp4ijIsLeftAsItIs() {
        // An own command which equals the one of its debug adapter, on purpose, so that a change of the debug adapter
        // doesn't reach it
        var settings = createNewSettings("index.js");
        var configuration = configuration(settings);
        configuration.setServerId(SERVER_ID);
        configuration.setCommand(COMMAND);

        assertEmpty(migrateAll(settings).reused());

        assertEquals(EnumSet.of(DebugAdapterField.COMMAND), configuration.getOwnDebugAdapterFields());
    }

    public void testARunConfigurationWhichTheMigrationExaminedIsNotExaminedAgain() {
        var settings = createSettings("index.js");
        copyOfServer(settings);
        migrate(settings);
        var configuration = configuration(settings);
        assertFalse(configuration.getOptions().isCopyOfDebugAdapter());
        // Then given an own command which equals the one of its debug adapter, on purpose
        configuration.setCommand(COMMAND);

        migrate(settings);

        assertEquals(EnumSet.of(DebugAdapterField.COMMAND), configuration.getOwnDebugAdapterFields());
    }

    // What the notification tells

    public void testTheNotificationListsTheRunConfigurationsWhichNowUseAnotherDebugAdapter() {
        var notifications = collectNotifications();
        var equal = equalDebugAdapter("equal-notification", "Equal");
        var settings = createSettings("index.js");
        copyOfServer(settings).setCommand(OTHER_COMMAND);

        migrate(settings);

        assertSize(1, notifications);
        assertEquals(DAPBundle.message("dap.migration.notification.content",
                        DAPBundle.message("dap.migration.notification.reused",
                                DAPBundle.message("dap.migration.notification.item", equal.getDisplayName(), "index.js"))),
                notifications.get(0).getContent());
    }

    public void testTheNotificationEscapesTheNames() {
        var notifications = collectNotifications();
        var settings = createSettings("a<b>&c.js");
        copyOfServer(settings).setCommand(OTHER_COMMAND);

        migrate(settings);

        assertSize(1, notifications);
        assertEquals(DAPBundle.message("dap.migration.notification.content",
                        DAPBundle.message("dap.migration.notification.created",
                                DAPBundle.message("dap.migration.notification.item",
                                        SERVER_NAME + " (a&lt;b&gt;&amp;c.js)", "a&lt;b&gt;&amp;c.js"))),
                notifications.get(0).getContent());
    }

    public void testARunConfigurationWhichCanNotBeConvertedKeepsItsValuesAndTheOthersAreConverted() throws Exception {
        var notifications = collectNotifications();
        var failing = new FailingDebugAdapter();
        DebugAdapterManager.getInstance().addDebugAdapterServerWithoutNotification(failing);
        var failed = createSettings("failed.js");
        var failedConfiguration = configuration(failed);
        failedConfiguration.setServerId(failing.getId());
        failedConfiguration.setCommand(OTHER_COMMAND);
        var converted = createSettings("converted.js");
        copyOfServer(converted).setCommand(OTHER_COMMAND);
        List<DAPRunConfigurationMigration.Result> results = new ArrayList<>();

        failing.failing = true;
        try {
            // The error which the migration logs, which would fail the test where its log is the one of the IDE
            LoggedErrorProcessor.executeWith(new LoggedErrorProcessor() {
                @Override
                public @NotNull Set<Action> processError(@NotNull String category, @NotNull String message,
                                                         String @NotNull [] details, @Nullable Throwable t) {
                    return EnumSet.noneOf(Action.class);
                }
            }, () -> results.add(migrateAll(failed, converted)));
        } finally {
            failing.failing = false;
        }
        var result = results.get(0);

        assertEquals(List.of("failed.js"), result.failed());
        assertEquals("it keeps its own values", EnumSet.of(DebugAdapterField.COMMAND),
                failedConfiguration.getOwnDebugAdapterFields());
        assertEquals(failing.getId(), failedConfiguration.getServerId());
        var copy = assertOneCreated(result.created(), SERVER_NAME + " (converted.js)", "converted.js");
        assertEquals(copy.getId(), configuration(converted).getServerId());
        assertSize(1, notifications);
        var notification = notifications.get(0);
        assertEquals(NotificationType.WARNING, notification.getType());
        assertEquals(DAPBundle.message("dap.migration.notification.content",
                        DAPBundle.message("dap.migration.notification.created",
                                DAPBundle.message("dap.migration.notification.item", SERVER_NAME + " (converted.js)",
                                        "converted.js"))
                                + DAPBundle.message("dap.migration.notification.failed", "failed.js")),
                notification.getContent());
    }

    // The last known name of the debug adapter

    public void testTheMigrationKeepsTheNameOfTheDebugAdapterWhichNamesItIfItIsRemoved() {
        var settings = createSettings("index.js");
        var configuration = copyOfServer(settings);

        migrate(settings);

        assertEquals(SERVER_NAME, configuration.getOptions().getLastKnownServerName());
        assertEquals("not an own name", "", configuration.getOptions().getOwnServerName());
        DebugAdapterManager.getInstance().removeDebugAdapterServer(server);
        assertEquals(SERVER_NAME + " (" + SERVER_ID + ")",
                configuration.getOptions().getMissingDebugAdapterLabel(SERVER_ID));
    }

    // A temporary run configuration

    public void testATemporaryRunConfigurationAddedLaterIsNotMigrated() {
        // The migration of the run configurations of the project, once it is open, is over
        var before = addToRunManager(createSettings("before.js"));
        copyOfServer(before);
        DAPRunConfigurationMigration.getInstance(getProject()).migrateAllLater();
        PlatformTestUtil.waitWithEventsDispatching("the run configurations of the project must be migrated",
                () -> configuration(before).getOwnDebugAdapterFields().isEmpty(), 10);
        var temporary = createSettings("temporary.js");
        temporary.setTemporary(true);
        copyOfServer(temporary).setCommand(OTHER_COMMAND);
        var kept = createSettings("kept.js");
        copyOfServer(kept).setCommand(OTHER_COMMAND);

        addToRunManager(temporary);
        addToRunManager(kept);

        // The one which is migrated was added after the temporary one
        PlatformTestUtil.waitWithEventsDispatching("the run configuration which was added must be migrated",
                () -> configuration(kept).getOwnDebugAdapterFields().isEmpty(), 10);
        assertEquals(EnumSet.allOf(DebugAdapterField.class), configuration(temporary).getOwnDebugAdapterFields());
        assertEquals(SERVER_ID, configuration(temporary).getServerId());
    }

    // Helpers

    /**
     * Migrates the given run configurations, and returns the debug adapters which the migration created.
     */
    private @NotNull Map<UserDefinedDebugAdapterServerDefinition, List<String>> migrate(
            @NotNull RunnerAndConfigurationSettings... settings) {
        return migrateAll(settings).created();
    }

    private @NotNull DAPRunConfigurationMigration.Result migrateAll(@NotNull RunnerAndConfigurationSettings... settings) {
        return DAPRunConfigurationMigration.getInstance(getProject()).migrate(List.of(settings));
    }

    private static void assertEmpty(@NotNull Map<UserDefinedDebugAdapterServerDefinition, List<String>> created) {
        assertTrue("no debug adapter is created: " + created.keySet(), created.isEmpty());
    }

    private static void assertSize(int size, @NotNull Map<UserDefinedDebugAdapterServerDefinition, List<String>> created) {
        assertSize(size, created.keySet());
    }

    private @NotNull UserDefinedDebugAdapterServerDefinition assertOneCreated(
            @NotNull Map<UserDefinedDebugAdapterServerDefinition, List<String>> created,
            @NotNull String name,
            @NotNull String... runConfigurations) {
        assertSize(1, created.keySet());
        var debugAdapter = created.keySet().iterator().next();
        assertEquals(name, debugAdapter.getDisplayName());
        assertEquals(List.of(runConfigurations), created.get(debugAdapter));
        assertSame("it is in the settings", debugAdapter,
                DebugAdapterManager.getInstance().getDebugAdapterServerById(debugAdapter.getId()));
        return debugAdapter;
    }

    private @NotNull List<DebugAdapterServerDefinition> createdDebugAdapters() {
        return DebugAdapterManager.getInstance().getDebugAdapterServers().stream()
                .filter(debugAdapter -> !debugAdaptersBefore.contains(debugAdapter.getId()))
                .toList();
    }

    /**
     * Creates a run configuration as an LSP4IJ before 0.31.0 stored it, which the migration examines.
     */
    private @NotNull RunnerAndConfigurationSettings createSettings(@NotNull String name) {
        var settings = createNewSettings(name);
        configuration(settings).getOptions().setCopyOfDebugAdapter();
        return settings;
    }

    /**
     * Creates a run configuration as this LSP4IJ does, which the migration leaves as it is.
     */
    private @NotNull RunnerAndConfigurationSettings createNewSettings(@NotNull String name) {
        var factory = DAPConfigurationType.getInstance().getConfigurationFactories()[0];
        return RunManager.getInstance(getProject()).createConfiguration(name, factory);
    }

    private @NotNull RunnerAndConfigurationSettings addToRunManager(@NotNull RunnerAndConfigurationSettings settings) {
        RunManager.getInstance(getProject()).addConfiguration(settings);
        added.add(settings);
        return settings;
    }

    private static @NotNull DAPRunConfiguration configuration(@NotNull RunnerAndConfigurationSettings settings) {
        return (DAPRunConfiguration) settings.getConfiguration();
    }

    /**
     * Gives the run configuration a copy of the debug adapter of the test, as an LSP4IJ before 0.31.0 stored it.
     */
    private static @NotNull DAPRunConfiguration copyOfServer(@NotNull RunnerAndConfigurationSettings settings) {
        return copyOf(configuration(settings));
    }

    /**
     * Asserts that the run configuration, whose copy equals its debug adapter in what the run uses, refers to it
     * without its own values, and that no debug adapter was created.
     */
    private void assertTheCopyIsDropped(@NotNull DAPRunConfiguration configuration) {
        assertEquals(SERVER_ID, configuration.getServerId());
        assertEquals(EnumSet.noneOf(DebugAdapterField.class), configuration.getOwnDebugAdapterFields());
        assertEquals(SERVER_ID + " is the only debug adapter of the test", 1, createdDebugAdapters().size());
    }

    /**
     * Adds to the settings a debug adapter with the values of a copy of the debug adapter of the test with
     * {@link #OTHER_COMMAND}, and its debug configurations, attach and installer.
     */
    private static @NotNull UserDefinedDebugAdapterServerDefinition equalDebugAdapter(@NotNull String id,
                                                                                      @NotNull String name) {
        var debugAdapter = new UserDefinedDebugAdapterServerDefinition(id, name, OTHER_COMMAND,
                new ArrayList<>(List.of(languageMapping())),
                new ArrayList<>(List.of(fileTypeMapping(), patternMapping())));
        debugAdapter.setUserEnvironmentVariables(Map.of("NODE_OPTIONS", "--max-old-space-size=4096"));
        debugAdapter.setDebugServerReadyPattern(READY_PATTERN);
        debugAdapter.setLaunchConfigurations(List.of(
                new LaunchConfiguration("launch_js", "Launch JavaScript file", LAUNCH, DebugMode.LAUNCH),
                new LaunchConfiguration("attach_js", "Attach to Node.js", ATTACH, DebugMode.ATTACH)));
        debugAdapter.setAttachAddress("localhost");
        debugAdapter.setAttachPort("$port");
        debugAdapter.setInstallerConfiguration(INSTALLER);
        DebugAdapterManager.getInstance().addDebugAdapterServerWithoutNotification(debugAdapter);
        return debugAdapter;
    }

    private static @NotNull DAPRunConfiguration copyOf(@NotNull DAPRunConfiguration configuration) {
        configuration.setServerId(SERVER_ID);
        configuration.setFile(FILE);
        configuration.setLaunchConfigurationId("launch_js");
        configuration.setAttachConfigurationId("attach_js");
        configuration.setCommand(COMMAND);
        configuration.setEnvData(EnvironmentVariablesData.create(Map.of("NODE_OPTIONS", "--max-old-space-size=4096"),
                true));
        configuration.setDebugServerWaitStrategy(DebugServerWaitStrategy.TRACE);
        configuration.setDebugServerReadyPattern(READY_PATTERN);
        configuration.setServerMappings(List.of(languageMapping(), fileTypeMapping(), patternMapping()));
        configuration.setServerName(SERVER_NAME);
        configuration.setServerUrl(URL);
        configuration.getOptions().setOwnInstallerConfiguration(INSTALLER);
        assertEquals(EnumSet.allOf(DebugAdapterField.class), configuration.getOwnDebugAdapterFields());
        return configuration;
    }

    // A language, a file type and patterns of the test IDE, so that they are in effect
    private static @NotNull ServerMappingSettings languageMapping() {
        return ServerMappingSettings.createLanguageMappingSettings("TEXT", null);
    }

    private static @NotNull ServerMappingSettings fileTypeMapping() {
        return ServerMappingSettings.createFileTypeMappingSettings("PLAIN_TEXT", "plaintext");
    }

    private static @NotNull ServerMappingSettings patternMapping() {
        return ServerMappingSettings.createFileNamePatternsMappingSettings(List.of("*.js", "*.mjs"), null);
    }

    /**
     * Loads a run configuration which LSP4IJ 0.30.3 stored, with its copy of its debug adapter.
     */
    private @NotNull RunnerAndConfigurationSettings load() throws Exception {
        var settings = createSettings("index.js");
        try (InputStream stream = DAPRunConfigurationMigrationTest.class.getResourceAsStream(FIXTURE)) {
            assertNotNull("The fixture " + FIXTURE + " is on the class path", stream);
            configuration(settings).readExternal(JDOMUtil.load(stream));
        }
        // The copy of the fixture, with the mappings of its debug adapter, which are those of the test
        server.setLanguageMappings(new ArrayList<>(List.of(
                ServerMappingSettings.createLanguageMappingSettings("JavaScript", null))));
        server.setFileTypeMappings(new ArrayList<>(List.of(
                ServerMappingSettings.createFileTypeMappingSettings("JavaScript", "javascript"),
                patternMapping())));
        return settings;
    }

    /**
     * Returns the run configuration of the given name as RunManager stores it in the workspace.
     */
    private @NotNull Element storedByRunManager(@NotNull String name) {
        Element state = RunManagerImpl.getInstanceImpl(getProject()).getState();
        return find(state, name);
    }

    private static @NotNull Element find(@NotNull Element element, @NotNull String name) {
        if ("configuration".equals(element.getName()) && name.equals(element.getAttributeValue("name"))
                && DAPConfigurationType.ID.equals(element.getAttributeValue("type"))) {
            return element;
        }
        for (var child : element.getChildren()) {
            try {
                return find(child, name);
            } catch (AssertionError e) {
                // Not in this child
            }
        }
        throw new AssertionError("No run configuration " + name + " in " + JDOMUtil.write(element));
    }

    private static @NotNull Element store(@NotNull DAPRunConfiguration configuration) {
        var element = new Element("configuration");
        configuration.writeExternal(element);
        return element;
    }

    private static @NotNull List<Element> envs(@NotNull Element stored) {
        var envs = stored.getChild("envs");
        return envs != null ? envs.getChildren() : List.of();
    }

    /**
     * Asserts that the migration left the run configuration as it was stored before: a copy, which runs as before.
     */
    private static void assertKeptAsACopy(@NotNull String before, @NotNull DAPRunConfiguration configuration) {
        assertTrue("it is still a copy", configuration.getOptions().isCopyOfDebugAdapter());
        assertEquals(before, JDOMUtil.write(store(configuration)));
    }

    private static @NotNull Set<String> optionNames(@NotNull Element stored) {
        return stored.getChildren("option").stream()
                .map(option -> option.getAttributeValue("name"))
                .collect(Collectors.toSet());
    }

    private @NotNull List<Notification> collectNotifications() {
        List<Notification> notifications = new ArrayList<>();
        getProject().getMessageBus().connect(getTestRootDisposable()).subscribe(Notifications.TOPIC,
                new Notifications() {
                    @Override
                    public void notify(@NotNull Notification notification) {
                        if (LSPNotificationConstants.LSP4IJ_GENERAL_NOTIFICATIONS_ID.equals(notification.getGroupId())
                                && DAPBundle.message("dap.migration.notification.title")
                                .equals(notification.getTitle())) {
                            notifications.add(notification);
                        }
                    }
                });
        return notifications;
    }

    private @NotNull DAPSettingsEditor createEditor() {
        var editor = new DAPSettingsEditor(getProject());
        Disposer.register(getTestRootDisposable(), editor);
        return editor;
    }

    private static @NotNull HyperlinkLabel link(@NotNull DAPSettingsEditor editor, @NotNull String key) {
        String text = DAPBundle.message(key);
        return UIUtil.findComponentsOfType(editor.getComponent(), HyperlinkLabel.class).stream()
                .filter(link -> text.equals(link.getText()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("No link " + text));
    }

    /**
     * Returns the text of the hint which names the own values, without its markup: the hint is the parent of the
     * panel of its links.
     */
    private static @NotNull String hintText(@NotNull DAPSettingsEditor editor) {
        var hint = (JComponent) link(editor, "dap.settings.editor.override.use").getParent().getParent();
        assertTrue("the hint is shown", isShown(editor, hint));
        return UIUtil.findComponentsOfType(hint, JEditorPane.class).stream()
                .map(DAPRunConfigurationMigrationTest::textOf)
                .collect(Collectors.joining());
    }

    private static boolean isShown(@NotNull DAPSettingsEditor editor, @NotNull JComponent component) {
        for (Component current = component; current != null && current != editor.getComponent();
             current = current.getParent()) {
            if (!current.isVisible()) {
                return false;
            }
        }
        return true;
    }

    private static @NotNull String textOf(@NotNull JEditorPane pane) {
        try {
            var document = pane.getDocument();
            return normalize(document.getText(0, document.getLength()));
        } catch (BadLocationException e) {
            throw new AssertionError(e);
        }
    }

    private static @NotNull String normalize(@NotNull String text) {
        return text.replaceAll("<[^>]+>", "").replaceAll("\\s+", " ").trim();
    }

    @SuppressWarnings("unchecked")
    private static @NotNull String selectedDebugAdapter(@NotNull DAPSettingsEditor editor) {
        String label = DAPBundle.message("dap.settings.editor.server.field");
        var combo = UIUtil.findComponentsOfType(editor.getComponent(), JLabel.class).stream()
                .filter(candidate -> label.equals(candidate.getText()))
                .map(candidate -> (JComboBox<Object>) candidate.getLabelFor())
                .findFirst()
                .orElseThrow(() -> new AssertionError("No field labeled " + label));
        var renderer = (ListCellRenderer<Object>) combo.getRenderer();
        var rendered = renderer.getListCellRendererComponent(new JBList<>(), combo.getSelectedItem(), 0, false, false);
        return ((JLabel) rendered).getText();
    }

    /**
     * A user-defined debug adapter whose installer can't be read once it fails, so that the copy which a conversion makes
     * of it fails, and only that conversion.
     */
    private static final class FailingDebugAdapter extends UserDefinedDebugAdapterServerDefinition {

        private volatile boolean failing;

        FailingDebugAdapter() {
            super("6d9a4b52-0c1e-4c4e-9b0f-2556aa000001", "Failing", "node failing.js", List.of(), List.of());
        }

        @Override
        public String getInstallerConfiguration() {
            if (failing) {
                throw new IllegalStateException("A debug adapter which fails, for the test");
            }
            return super.getInstallerConfiguration();
        }
    }

    /**
     * A debug adapter of a plugin, which its extension point brings.
     */
    private static final class PluginDebugAdapter extends DebugAdapterServerDefinition {

        PluginDebugAdapter() {
            super("com.example.plugin.migrationTest", "Plugin debug adapter");
        }

        @Override
        protected @NotNull DebugAdapterDescriptorFactory createFactory() {
            return new DebugAdapterDescriptorFactory() {
            };
        }

        @Override
        protected @Nullable List<ServerMapping> getServerMappings() {
            return List.of();
        }
    }

    /**
     * A run configuration of a plugin, a subclass of the one of LSP4IJ.
     */
    private static final class PluginRunConfiguration extends DAPRunConfiguration {

        PluginRunConfiguration(@NotNull Project project, @NotNull ConfigurationFactory factory) {
            super(project, factory, "Plugin run configuration");
        }
    }

    /**
     * A run configuration type of a plugin, whose run configurations are of the class of LSP4IJ.
     */
    private static final class PluginConfigurationType extends ConfigurationTypeBase {

        PluginConfigurationType() {
            super("DAPRunConfigurationMigrationTestPluginType", "Plugin", null,
                    NotNullLazyValue.createValue(() -> AllIcons.Debugger.Console));
            addFactory(new ConfigurationFactory(this) {

                @Override
                public @NotNull String getId() {
                    return "DAPRunConfigurationMigrationTestPluginType";
                }

                @Override
                public @NotNull RunConfiguration createTemplateConfiguration(@NotNull Project project) {
                    return new DAPRunConfiguration(project, this, "Plugin type run configuration");
                }

                @Override
                public @Nullable Class<? extends BaseState> getOptionsClass() {
                    return DAPRunConfigurationOptions.class;
                }
            });
        }
    }
}
