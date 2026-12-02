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
package com.redhat.devtools.lsp4ij.dap.memory;

import com.intellij.icons.AllIcons;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.DefaultActionGroup;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.diff.DiffColors;
import com.intellij.openapi.editor.colors.EditorColors;
import com.intellij.openapi.editor.colors.EditorColorsManager;
import com.intellij.openapi.editor.colors.EditorFontType;
import com.intellij.openapi.fileEditor.FileEditor;
import com.intellij.openapi.fileEditor.FileEditorState;
import com.intellij.openapi.project.DumbAwareAction;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.UserDataHolderBase;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.ui.ScrollPaneFactory;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBTextField;
import com.intellij.ui.table.JBTable;
import com.intellij.util.concurrency.AppExecutorUtil;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;
import com.intellij.xdebugger.XDebugSessionListener;
import com.redhat.devtools.lsp4ij.dap.DAPBundle;
import com.redhat.devtools.lsp4ij.dap.client.DAPStackFrame;
import org.eclipse.lsp4j.debug.EvaluateArgumentsContext;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.eclipse.lsp4j.debug.InvalidatedAreas;
import org.jetbrains.annotations.TestOnly;

import javax.swing.DefaultCellEditor;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JTable;
import javax.swing.JTextField;
import javax.swing.JViewport;
import javax.swing.table.DefaultTableCellRenderer;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Font;
import java.awt.Point;
import java.awt.Rectangle;
import java.beans.PropertyChangeListener;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;

import static com.redhat.devtools.lsp4ij.dap.memory.MemoryTableModel.ADDRESS_COLUMN;
import static com.redhat.devtools.lsp4ij.dap.memory.MemoryTableModel.BYTES_PER_ROW;
import static com.redhat.devtools.lsp4ij.dap.memory.MemoryTableModel.FIRST_ASCII_COLUMN;
import static com.redhat.devtools.lsp4ij.dap.memory.MemoryTableModel.FIRST_HEX_COLUMN;

/**
 * The editor of a Memory view (#2112): a table of the memory around a memory reference, a row of 16 bytes at a time,
 * in hexadecimal and in ASCII, which reads its pages with 'readMemory' as it shows them. It opens on the row of the
 * memory reference.
 * <p>
 * While the program runs, the view greys out and reads nothing; at the next stop, it reads again the pages that it
 * shows, and marks the bytes that changed. A 'memory' event of its memory reference reads again the pages that it
 * names, and an 'invalidated' event of all the areas all the pages. A read whose page is scrolled out of view is
 * cancelled.
 * </p>
 */
public class DAPMemoryFileEditor extends UserDataHolderBase implements FileEditor {

    private final @NotNull DAPMemoryFile file;
    private final @NotNull MemoryPageCache cache;
    private final @NotNull MemoryTableModel model;
    private final @NotNull JBTable table;
    private final @NotNull Project project;
    private final @NotNull JBTextField address = new JBTextField();
    private final @NotNull JBLabel status = new JBLabel();
    private final @NotNull JBLabel readOnly = new JBLabel();
    // The offsets of the bytes whose writes are done, for the tests
    private final @NotNull List<Integer> written = new CopyOnWriteArrayList<>();
    private final @NotNull JPanel component = new JPanel(new BorderLayout());
    private final @NotNull CompletableFuture<Void> referenceShown = new CompletableFuture<>();
    private volatile boolean disposed;
    // The memory reference which asking for the expression again gave, for the tests
    private final @NotNull CompletableFuture<String> referenceAskedAgain = new CompletableFuture<>();

    public DAPMemoryFileEditor(@NotNull Project project, @NotNull DAPMemoryFile file) {
        this.project = project;
        this.file = file;
        this.cache = new MemoryPageCache(file.getClient(), file::getMemoryReference, this::pageRead);
        this.model = new MemoryTableModel(cache);
        this.table = createTable(model);
        var actions = new DefaultActionGroup(new GoToAddressAction(), new RefreshAction());
        var toolbar = ActionManager.getInstance().createActionToolbar("DAPMemoryView", actions, true);
        toolbar.setTargetComponent(table);
        address.getEmptyText().setText(DAPBundle.message("dap.memory.go.to.address.placeholder"));
        address.setColumns(24);
        address.addActionListener(e -> goToAddress(address.getText()));
        var addressAndToolbar = new JPanel(new BorderLayout());
        addressAndToolbar.add(address, BorderLayout.CENTER);
        addressAndToolbar.add(toolbar.getComponent(), BorderLayout.EAST);
        status.setBorder(JBUI.Borders.empty(0, 8));
        readOnly.setBorder(JBUI.Borders.empty(0, 8));
        readOnly.setForeground(UIUtil.getContextHelpForeground());
        var north = new JPanel(new BorderLayout());
        north.add(addressAndToolbar, BorderLayout.WEST);
        north.add(status, BorderLayout.CENTER);
        north.add(readOnly, BorderLayout.EAST);
        component.add(north, BorderLayout.NORTH);
        var scrollPane = ScrollPaneFactory.createScrollPane(table);
        // A read whose page is scrolled out of view is cancelled
        scrollPane.getViewport().addChangeListener(e -> retainShownPages(table.getVisibleRect()));
        component.add(scrollPane, BorderLayout.CENTER);
        followTheSession();
        if (file.getClient() != null && file.getClient().isSupportsWriteMemoryRequest()) {
            model.setWriter(this::write);
        } else {
            readOnly.setText(DAPBundle.message("dap.memory.read.only"));
        }
        showReference();
    }

    /**
     * Writes the given byte with 'writeMemory', all of it or nothing ({@code allowPartial: false}): a byte which the
     * debug adapter can't write is refused, and its error shows. Then the page of the byte is read again, and the
     * Variables view asks for its values again, since the debug adapter is not to send an event for its own write.
     */
    private void write(int offset, byte value) {
        var client = file.getClient();
        if (client == null) {
            return;
        }
        CompletableFuture.supplyAsync(() -> client.writeMemory(file.getMemoryReference(), offset, new byte[]{value}, false),
                        AppExecutorUtil.getAppExecutorService())
                .thenCompose(response -> response)
                .whenComplete((response, error) -> onEdt(() -> {
                    status.setText(error != null ?
                            DAPBundle.message("dap.memory.write.failed", MemoryPageCache.messageOf(error)) : "");
                    cache.invalidate(offset, offset + 1);
                    table.repaint();
                    client.getSession().rebuildViews();
                    written.add(offset);
                }));
    }

    /**
     * Follows the debug session: its stops, its runs and its end, and the 'memory' and 'invalidated' events of its
     * debug adapter.
     */
    private void followTheSession() {
        var client = file.getClient();
        if (client == null) {
            ended();
            return;
        }
        client.getSession().addSessionListener(new XDebugSessionListener() {
            @Override
            public void sessionPaused() {
                onEdt(DAPMemoryFileEditor.this::stopped);
            }

            @Override
            public void sessionResumed() {
                onEdt(DAPMemoryFileEditor.this::running);
            }

            @Override
            public void sessionStopped() {
                onEdt(DAPMemoryFileEditor.this::ended);
            }
        }, this);
        client.addMemoryListener(event -> {
            // As VS Code, which compares the memory references only
            if (file.getMemoryReference().equals(event.getMemoryReference())) {
                int from = event.getOffset();
                int to = from + event.getCount();
                onEdt(() -> {
                    cache.invalidate(from, to);
                    table.repaint();
                });
            }
        }, this);
        client.addInvalidatedListener(event -> {
            // The areas don't name memory: all of them, or none, read the memory again
            var areas = event.getAreas();
            if (areas == null || areas.length == 0 || Arrays.asList(areas).contains(InvalidatedAreas.ALL)) {
                onEdt(() -> {
                    if (!model.isRunning()) {
                        cache.invalidateAll();
                        table.repaint();
                    }
                });
            }
        }, this);
    }

    private void stopped() {
        cache.stop();
        model.setRunning(false);
        status.setText("");
        table.repaint();
        // The page of the memory reference first, which tells whether the memory reference still reads
        cache.page(0).whenComplete((page, error) -> onEdt(() -> {
            if (error == null && cache.isReferenceLost()) {
                askForTheMemoryReferenceAgain();
            }
        }));
    }

    /**
     * Asks the debug adapter for the expression of the view again, when its memory reference no longer reads, as one
     * of vscode-js-debug, which is valid only until the program continues: its value gives the memory reference that
     * the view shows from now on. The view says that its memory is lost when it has no expression, or when the value
     * of its expression has no other memory reference.
     */
    private void askForTheMemoryReferenceAgain() {
        var client = file.getClient();
        String expression = file.getExpression();
        if (client == null || expression == null) {
            status.setText(DAPBundle.message("dap.memory.reference.lost"));
            return;
        }
        Integer frameId = client.getSession().getCurrentStackFrame() instanceof DAPStackFrame frame ? frame.getFrameId() : null;
        client.evaluate(expression, frameId, EvaluateArgumentsContext.WATCH)
                .whenComplete((response, error) -> onEdt(() -> {
                    if (model.isRunning()) {
                        return;
                    }
                    String memoryReference = error == null && response != null ? response.getMemoryReference() : null;
                    if (memoryReference == null || memoryReference.equals(file.getMemoryReference())) {
                        status.setText(DAPBundle.message("dap.memory.reference.lost"));
                        return;
                    }
                    file.setMemoryReference(memoryReference);
                    cache.forgetReads();
                    table.repaint();
                    referenceAskedAgain.complete(memoryReference);
                }));
    }

    private void running() {
        cache.run();
        model.setRunning(true);
        status.setText(DAPBundle.message("dap.memory.running"));
        table.repaint();
    }

    private void ended() {
        cache.run();
        model.setRunning(true);
        status.setText(DAPBundle.message("dap.memory.ended"));
        table.repaint();
    }

    /**
     * Cancels the reads of the pages which the given rectangle of the table doesn't show.
     */
    private void retainShownPages(@NotNull Rectangle shown) {
        // Until the view shows the memory reference, it shows the first rows, whose pages it doesn't read: the read of
        // the page of the memory reference, which it waits for, is kept
        if (shown.height <= 0 || !referenceShown.isDone()) {
            return;
        }
        int first = Math.max(0, table.rowAtPoint(new Point(0, shown.y)));
        int last = table.rowAtPoint(new Point(0, shown.y + shown.height - 1));
        retainPages(first, last >= 0 ? last : model.getRowCount() - 1);
    }

    private void retainPages(int firstRow, int lastRow) {
        int firstPage = Math.floorDiv(model.getRowOffset(firstRow), MemoryPage.SIZE);
        int lastPage = Math.floorDiv(model.getRowOffset(lastRow) + BYTES_PER_ROW - 1, MemoryPage.SIZE);
        cache.retain(IntStream.rangeClosed(firstPage, lastPage).boxed().toList());
    }

    private void onEdt(@NotNull Runnable runnable) {
        ApplicationManager.getApplication().invokeLater(() -> {
            if (!disposed) {
                runnable.run();
            }
        }, ModalityState.any());
    }

    /**
     * Opens the Memory view of the memory of the given expression or address, in a tab of its own: the debug adapter
     * evaluates it in the current frame, and its value gives the memory reference. When the debug adapter gives no
     * memory reference for an address, the address is the memory reference, as debug adapters such as lldb-dap and GDB
     * take it. Otherwise, the view says why.
     *
     * @param text the expression or the address.
     * @return the file of the Memory view which it opens, or null when it opens none.
     */
    private @NotNull CompletableFuture<@Nullable DAPMemoryFile> goToAddress(@NotNull String text) {
        var client = file.getClient();
        String expression = text.trim();
        if (client == null || expression.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }
        Integer frameId = client.getSession().getCurrentStackFrame() instanceof DAPStackFrame frame ? frame.getFrameId() : null;
        var opened = new CompletableFuture<@Nullable DAPMemoryFile>();
        client.evaluate(expression, frameId, EvaluateArgumentsContext.WATCH)
                .whenComplete((response, error) -> onEdt(() -> {
                    String memoryReference = error == null && response != null ? response.getMemoryReference() : null;
                    if (memoryReference == null && MemoryAddress.parse(expression) != null) {
                        memoryReference = expression;
                    }
                    if (memoryReference == null) {
                        status.setText(DAPBundle.message("dap.memory.go.to.address.failed", expression,
                                error != null ? MemoryPageCache.messageOf(error) : DAPBundle.message("dap.memory.go.to.address.no.memory")));
                        opened.complete(null);
                        return;
                    }
                    status.setText("");
                    // The expression is asked for again if its memory reference no longer reads at a stop
                    opened.complete(DAPMemoryFile.open(project, client, expression, memoryReference, expression));
                }));
        return opened;
    }

    /**
     * Opens the Memory view of the expression or the address typed beside the toolbar.
     */
    private final class GoToAddressAction extends DumbAwareAction {

        GoToAddressAction() {
            super(DAPBundle.message("dap.memory.go.to.address"), DAPBundle.message("dap.memory.go.to.address.description"),
                    AllIcons.Actions.Forward);
        }

        @Override
        public @NotNull ActionUpdateThread getActionUpdateThread() {
            return ActionUpdateThread.EDT;
        }

        @Override
        public void update(@NotNull AnActionEvent e) {
            e.getPresentation().setEnabled(!model.isRunning() && !address.getText().isBlank());
        }

        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            goToAddress(address.getText());
        }
    }

    /**
     * Reads the page of the memory reference first: its address aligns the rows, which then show the memory reference.
     */
    private void showReference() {
        status.setText(DAPBundle.message("dap.memory.reading"));
        cache.page(0).thenAccept(page -> ApplicationManager.getApplication().invokeLater(() -> {
            if (disposed) {
                return;
            }
            model.setReferenceAddress(page.address());
            model.fireTableDataChanged();
            status.setText(page.error() != null ? page.error() : "");
            int row = model.getReferenceRow();
            int column = FIRST_HEX_COLUMN - model.getRowOffset(row);
            table.changeSelection(row, column, false, false);
            // The row of the memory reference in the middle of the view, which starts at a row
            if (table.getParent() instanceof JViewport viewport) {
                int rowHeight = table.getRowHeight();
                int visibleRows = Math.max(1, viewport.getExtentSize().height / rowHeight);
                viewport.setViewPosition(new Point(0, Math.max(0, row - visibleRows / 2) * rowHeight));
            }
            referenceShown.complete(null);
        }, ModalityState.any()));
    }

    private void pageRead(int index) {
        onEdt(() -> model.pageRead(index));
    }

    private @NotNull JBTable createTable(@NotNull MemoryTableModel model) {
        var table = new JBTable(model);
        Font font = EditorColorsManager.getInstance().getGlobalScheme().getFont(EditorFontType.PLAIN);
        table.setFont(font);
        table.getTableHeader().setFont(font);
        table.getTableHeader().setReorderingAllowed(false);
        table.getTableHeader().setDefaultRenderer(new HeaderRenderer());
        table.setAutoResizeMode(JTable.AUTO_RESIZE_OFF);
        table.setCellSelectionEnabled(true);
        table.setShowGrid(false);
        table.setStriped(false);
        var metrics = table.getFontMetrics(font);
        table.setRowHeight(metrics.getHeight() + JBUI.scale(4));
        int gap = JBUI.scale(8);
        for (int column = 0; column < model.getColumnCount(); column++) {
            int width;
            // A cell is as wide as its text, with the gap before it which the renderer leaves (gapBefore)
            if (column == ADDRESS_COLUMN) {
                width = metrics.stringWidth("0000000000000000") + 2 * gap;
            } else if (column < FIRST_ASCII_COLUMN) {
                width = metrics.stringWidth("00") + gap + gapBefore(column);
            } else {
                width = metrics.charWidth('W') + JBUI.scale(2) + gapBefore(column);
            }
            var tableColumn = table.getColumnModel().getColumn(column);
            tableColumn.setMinWidth(width);
            tableColumn.setPreferredWidth(width);
            tableColumn.setMaxWidth(width);
        }
        table.setDefaultRenderer(Object.class, new MemoryCellRenderer());
        table.setDefaultEditor(Object.class, new ByteCellEditor(font));
        return table;
    }

    /**
     * Returns the gap before the text of the cells of the given column: before the addresses, between the halves of
     * a row, and before the ASCII characters.
     */
    private static int gapBefore(int column) {
        return column == ADDRESS_COLUMN || column == FIRST_HEX_COLUMN + BYTES_PER_ROW / 2 || column == FIRST_ASCII_COLUMN ?
                JBUI.scale(8) : 0;
    }

    /**
     * Draws the bytes in the editor font: the hexadecimal and the ASCII ones centred, the addresses, the
     * non-printable characters and the unreadable bytes quiet, and the row of the memory reference highlighted.
     */
    private final class MemoryCellRenderer extends DefaultTableCellRenderer {

        @Override
        public Component getTableCellRendererComponent(JTable table, Object value, boolean isSelected, boolean hasFocus,
                                                       int row, int column) {
            super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column);
            setFont(table.getFont());
            setHorizontalAlignment(column == ADDRESS_COLUMN ? LEFT : CENTER);
            if (!isSelected) {
                // While the program runs, all the bytes are those of its last stop
                boolean quiet = model.isRunning() || column == ADDRESS_COLUMN
                        || ".".equals(value) || "?".equals(value) || "??".equals(value);
                setForeground(quiet ? UIUtil.getContextHelpForeground() : table.getForeground());
                var scheme = EditorColorsManager.getInstance().getGlobalScheme();
                Color reference = scheme.getColor(EditorColors.CARET_ROW_COLOR);
                Color changed = scheme.getAttributes(DiffColors.DIFF_MODIFIED).getBackgroundColor();
                if (model.isChanged(row, column) && changed != null) {
                    setBackground(changed);
                } else {
                    setBackground(row == model.getReferenceRow() && reference != null ? reference : table.getBackground());
                }
            }
            setBorder(JBUI.Borders.emptyLeft(gapBefore(column)));
            setToolTipText(model.getError(row));
            return this;
        }
    }

    /**
     * Edits a byte: two hexadecimal digits at most in a hexadecimal cell, or one ASCII character in an ASCII one. Other
     * text is refused, with the error outline, and the cell stays in edition.
     */
    private static final class ByteCellEditor extends DefaultCellEditor {

        private boolean hex;

        ByteCellEditor(@NotNull Font font) {
            super(new JBTextField());
            var field = (JBTextField) getComponent();
            field.setFont(font);
            field.setHorizontalAlignment(JTextField.CENTER);
            // The outline of the cell being typed in
            field.setBorder(JBUI.Borders.customLine(JBUI.CurrentTheme.Focus.focusColor(), 1));
        }

        @Override
        public Component getTableCellEditorComponent(JTable table, Object value, boolean isSelected, int row, int column) {
            hex = column < FIRST_ASCII_COLUMN;
            var field = (JBTextField) super.getTableCellEditorComponent(table, value, isSelected, row, column);
            field.putClientProperty("JComponent.outline", null);
            field.selectAll();
            return field;
        }

        @Override
        public boolean stopCellEditing() {
            var field = (JBTextField) getComponent();
            if (MemoryTableModel.parse(field.getText(), hex) == null) {
                field.putClientProperty("JComponent.outline", "error");
                return false;
            }
            return super.stopCellEditing();
        }
    }

    /**
     * Draws the header as the cells, without the padding of the default header, which the narrow columns of the bytes
     * have no room for.
     */
    private static final class HeaderRenderer extends DefaultTableCellRenderer {

        @Override
        public Component getTableCellRendererComponent(JTable table, Object value, boolean isSelected, boolean hasFocus,
                                                       int row, int column) {
            super.getTableCellRendererComponent(table, value, false, false, row, column);
            setFont(table.getFont());
            setHorizontalAlignment(column == ADDRESS_COLUMN ? LEFT : CENTER);
            setForeground(UIUtil.getContextHelpForeground());
            setBackground(table.getTableHeader().getBackground());
            setBorder(JBUI.Borders.emptyLeft(gapBefore(column)));
            return this;
        }
    }

    /**
     * Reads the memory again, as it is now.
     */
    private final class RefreshAction extends DumbAwareAction {

        RefreshAction() {
            super(DAPBundle.message("dap.memory.refresh"), DAPBundle.message("dap.memory.refresh.description"),
                    AllIcons.Actions.Refresh);
        }

        @Override
        public @NotNull ActionUpdateThread getActionUpdateThread() {
            return ActionUpdateThread.EDT;
        }

        @Override
        public void update(@NotNull AnActionEvent e) {
            e.getPresentation().setEnabled(!model.isRunning());
        }

        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            cache.invalidateAll();
            table.repaint();
        }
    }

    /**
     * Returns the rows of the view.
     *
     * @return the rows of the view.
     */
    @TestOnly
    public @NotNull MemoryTableModel getModel() {
        return model;
    }

    /**
     * Returns a future which completes once the view shows the memory reference.
     *
     * @return a future which completes once the view shows the memory reference.
     */
    @TestOnly
    public @NotNull CompletableFuture<Void> getReferenceShown() {
        return referenceShown;
    }

    /**
     * Returns a future which completes with the memory reference that asking for the expression of the view again
     * gave, once it did.
     *
     * @return a future which completes with the memory reference that asking for the expression again gave.
     */
    @TestOnly
    public @NotNull CompletableFuture<String> getReferenceAskedAgain() {
        return referenceAskedAgain;
    }

    /**
     * Shows the given rows, as scrolling to them does: the reads of the pages that they don't show are cancelled.
     *
     * @param firstRow the first row shown.
     * @param lastRow  the last row shown.
     */
    @TestOnly
    public void showRows(int firstRow, int lastRow) {
        retainPages(firstRow, lastRow);
    }

    /**
     * Returns what the view says beside its toolbar, as that the program runs.
     *
     * @return the status of the view.
     */
    @TestOnly
    public @NotNull String getStatusText() {
        return status.getText();
    }

    /**
     * Opens the Memory view of the given expression or address, as Go to Address does.
     *
     * @param text the expression or the address.
     * @return the file of the Memory view which it opens, or null when it opens none.
     */
    @TestOnly
    public @NotNull CompletableFuture<@Nullable DAPMemoryFile> goToAddressForTest(@NotNull String text) {
        return goToAddress(text);
    }

    /**
     * Returns the offsets of the bytes whose writes are done, failed or not.
     *
     * @return the offsets of the bytes whose writes are done.
     */
    @TestOnly
    public @NotNull List<Integer> getWritten() {
        return written;
    }

    /**
     * Returns the table of the bytes.
     *
     * @return the table of the bytes.
     */
    @TestOnly
    public @NotNull JBTable getTable() {
        return table;
    }

    /**
     * Returns what the view says when it is read-only.
     *
     * @return what the view says when it is read-only, or an empty text.
     */
    @TestOnly
    public @NotNull String getReadOnlyText() {
        return readOnly.getText();
    }

    @Override
    public @NotNull JComponent getComponent() {
        return component;
    }

    @Override
    public @Nullable JComponent getPreferredFocusedComponent() {
        return table;
    }

    @Override
    public @NotNull String getName() {
        return DAPBundle.message("dap.memory.editor.name");
    }

    @Override
    public @NotNull VirtualFile getFile() {
        return file;
    }

    @Override
    public void setState(@NotNull FileEditorState state) {
    }

    @Override
    public boolean isModified() {
        return false;
    }

    @Override
    public boolean isValid() {
        return !disposed;
    }

    @Override
    public void addPropertyChangeListener(@NotNull PropertyChangeListener listener) {
    }

    @Override
    public void removePropertyChangeListener(@NotNull PropertyChangeListener listener) {
    }

    @Override
    public void dispose() {
        disposed = true;
    }
}
