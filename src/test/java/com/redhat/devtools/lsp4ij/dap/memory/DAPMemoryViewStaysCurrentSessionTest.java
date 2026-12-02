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

import com.redhat.devtools.lsp4ij.dap.DAPBundle;

import java.util.List;

import static com.redhat.devtools.lsp4ij.dap.memory.MemoryServer.BUF;
import static com.redhat.devtools.lsp4ij.dap.memory.MemoryServer.BUF_REFERENCE;
import static com.redhat.devtools.lsp4ij.dap.memory.MemoryTableModel.FIRST_ASCII_COLUMN;
import static com.redhat.devtools.lsp4ij.dap.memory.MemoryTableModel.FIRST_HEX_COLUMN;

/**
 * The Memory view stays right as the program runs and stops: it greys out while the program runs, reads again the
 * pages it shows at the next stop and marks the bytes that changed; a 'memory' or an 'invalidated' event reads them
 * again, and a read scrolled out of view is cancelled (#2112).
 */
public class DAPMemoryViewStaysCurrentSessionTest extends DAPMemorySessionTestCase {

    private static final String BUF_ROW = "00007FFEEFBFF5A0  48 65 6C 6C 6F 2C 20 77  6F 72 6C 64 21 00 00 00  Hello, world!...";
    private static final String BUF_ROW_AFTER_THE_STEP = "00007FFEEFBFF5A0  48 65 6C 6C 6F 2C 20 57  6F 72 6C 64 21 00 00 00  Hello, World!...";

    public void testAStepReadsTheShownBytesAgainAndMarksThoseThatChanged() throws Exception {
        debug(true, true);
        var model = openView(BUF_REFERENCE).getModel();
        int row = model.getReferenceRow();
        assertEquals(List.of(BUF_ROW), rows(model, row, row));
        int reads = server.getReads().size();

        // buf[7] = 'W'
        server.step(BUF + 7, new byte[]{'W'});

        await("the bytes after the step", () -> BUF_ROW_AFTER_THE_STEP.equals(model.getRowText(row)));
        assertTrue(model.isChanged(row, FIRST_HEX_COLUMN + 7));
        assertTrue(model.isChanged(row, FIRST_ASCII_COLUMN + 7));
        assertFalse(model.isChanged(row, FIRST_HEX_COLUMN + 6));
        // Only the page that the view shows, once
        assertEquals(List.of(BUF_REFERENCE + " 0 4096"), readsAfter(reads));
    }

    public void testAMemoryReferenceWhichNoLongerReadsAtTheNextStopIsAskedForAgain() throws Exception {
        debug(true, true);
        // As vscode-js-debug, whose memory references are valid only until the program continues
        server.referencesPerStop();
        var buf = variable("buf");
        assertEquals("buf@1", buf.getVariable().getMemoryReference());
        var editor = openView("buf@1", buf.getExpression());
        var model = editor.getModel();
        int row = model.getReferenceRow();
        assertEquals(List.of(BUF_ROW), rows(model, row, row));

        server.step(BUF + 7, new byte[]{'W'});

        assertEquals("buf@2", await("the memory reference asked for again", editor.getReferenceAskedAgain()));
        await("the bytes after the step", () -> BUF_ROW_AFTER_THE_STEP.equals(model.getRowText(row)));
        assertTrue(model.isChanged(row, FIRST_HEX_COLUMN + 7));
        assertFalse(model.isChanged(row, FIRST_HEX_COLUMN + 6));
        assertEquals("", editor.getStatusText());
    }

    public void testAMemoryReferenceWhichNoLongerReadsWithoutAnExpressionSaysSo() throws Exception {
        debug(true, true);
        server.referencesPerStop();
        var editor = openView("buf@1", null);
        var model = editor.getModel();
        int row = model.getReferenceRow();
        rows(model, row, row);

        server.step(BUF + 7, new byte[]{'W'});

        await("the lost memory", () -> DAPBundle.message("dap.memory.reference.lost").equals(editor.getStatusText()));
        assertFalse(editor.getReferenceAskedAgain().isDone());
    }

    public void testWhileTheProgramRunsTheViewGreysOutAndReadsNothing() throws Exception {
        debug(true, true);
        var editor = openView(BUF_REFERENCE);
        var model = editor.getModel();
        int row = model.getReferenceRow();
        rows(model, row, row);
        int reads = server.getReads().size();

        server.run();

        await("the view greys out", model::isRunning);
        assertEquals(DAPBundle.message("dap.memory.running"), editor.getStatusText());
        // The bytes of the last stop, and no read, also of a page not read yet
        assertEquals(BUF_ROW, model.getRowText(row));
        assertEquals("", model.getValueAt(row - 1000, FIRST_HEX_COLUMN));
        assertEquals(List.of(), readsAfter(reads));

        server.stop();

        await("the bytes at the stop", () -> {
            model.getRowText(row);
            return !model.isRunning() && model.isRead(row);
        });
        assertEquals("", editor.getStatusText());
    }

    public void testAMemoryEventReadsAgainThePagesThatItNames() throws Exception {
        debug(true, true);
        var model = openView(BUF_REFERENCE).getModel();
        int row = model.getReferenceRow();
        rows(model, row, row);
        int reads = server.getReads().size();
        // As after a 'setVariable' which changed buf
        server.put(BUF + 7, new byte[]{'W'});

        // The memory of another memory reference first, which the view doesn't read again
        server.sendMemoryEvent(MemoryServer.reference(BUF + 0x10000), 0, 16);
        server.sendMemoryEvent(BUF_REFERENCE, 7, 1);

        await("the bytes after the memory event", () -> BUF_ROW_AFTER_THE_STEP.equals(model.getRowText(row)));
        assertTrue(model.isChanged(row, FIRST_HEX_COLUMN + 7));
        assertEquals(List.of(BUF_REFERENCE + " 0 4096"), readsAfter(reads));
    }

    public void testAnInvalidatedEventOfAllTheAreasReadsTheMemoryAgain() throws Exception {
        debug(true, true);
        var model = openView(BUF_REFERENCE).getModel();
        int row = model.getReferenceRow();
        rows(model, row, row);
        int reads = server.getReads().size();
        server.put(BUF + 7, new byte[]{'W'});

        // The variables only first, which don't name memory
        server.sendInvalidated("variables");
        server.sendInvalidated();

        await("the bytes after the invalidated event", () -> BUF_ROW_AFTER_THE_STEP.equals(model.getRowText(row)));
        assertEquals(List.of(BUF_REFERENCE + " 0 4096"), readsAfter(reads));
    }

    public void testAReadScrolledOutOfViewIsCancelled() throws Exception {
        debug(true, true);
        var editor = openView(BUF_REFERENCE);
        var model = editor.getModel();
        int row = model.getReferenceRow();
        rows(model, row, row);
        server.holdReads();
        // A row of the next page, which the debug adapter is slow to read
        int far = model.getRow(5000);
        model.getRowText(far);
        await("the read of the next page", () -> server.getReads().size() == 2);
        int readId = server.getReadIds().get(1);

        editor.showRows(row - 10, row + 10);

        await("the cancel of the read", () -> server.getCancels().contains(readId));
        assertFalse(model.isRead(far));
    }

    public void testTheViewSaysWhenTheSessionEnded() throws Exception {
        debug(true, true);
        var editor = openView(BUF_REFERENCE);

        session.stop();

        await("the end of the session", () -> DAPBundle.message("dap.memory.ended").equals(editor.getStatusText()));
        assertTrue(editor.getModel().isRunning());
    }

    private List<String> readsAfter(int count) {
        return server.getReads().subList(count, server.getReads().size()).stream()
                .map(read -> read.getMemoryReference() + " " + read.getOffset() + " " + read.getCount())
                .toList();
    }
}
