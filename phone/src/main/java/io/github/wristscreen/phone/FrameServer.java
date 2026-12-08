package io.github.wristscreen.phone;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothServerSocket;
import android.bluetooth.BluetoothSocket;

import io.github.wristscreen.shared.Wire;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.function.Consumer;

final class FrameServer implements Closeable {
    private static final int MAX_QUEUED_MOVES = 32;
    interface Listener {
        void onConnected(String deviceName, Consumer<byte[]> sink);
        void onDisconnected();
        void onClosed(String reason);
    }

    interface StudyActionListener {
        default void onUndoSupported() {}
        default void onSaveSupported() {}
        default void onHistorySupported() {}
        default void onSessionSupported() {}
        default void onStudyPage(int requestId, int kind, int offset) {}
        void onStudyAck(long token);
        void onStudyAction(long token, int action);
    }

    private final StudyActionListener study;
    private Wire.StudyTag active = Wire.PLAIN;
    private boolean activeNativeText;
    private boolean undoSupported;
    private boolean saveSupported;
    private boolean historySupported;
    private boolean sessionSupported;
    private byte[] menuReply;
    private boolean acknowledged;
    private boolean used;
    private final BluetoothAdapter adapter;
    private final String allowedAddress;
    private final Listener listener;
    private BluetoothServerSocket server;
    private BluetoothSocket peer;
    private final ArrayDeque<byte[]> pending = new ArrayDeque<>();
    private boolean started;
    private boolean closed;

    FrameServer(BluetoothAdapter adapter, String allowedAddress, Listener listener) {
        this(adapter, allowedAddress, listener, null);
    }

    FrameServer(BluetoothAdapter adapter, String allowedAddress, Listener listener, StudyActionListener study) {
        this.study = study;
        this.adapter = adapter;
        this.allowedAddress = allowedAddress;
        this.listener = listener;
    }

    synchronized void start() {
        if (started || closed) return;
        started = true;
        new Thread(this::serve, "WristScreen-Bluetooth").start();
    }

    synchronized boolean isConnected() {
        return peer != null;
    }

    // A new screen supersedes every pending update. Page moves on the same card are ordered.
    private synchronized void offer(BluetoothSocket session, byte[] frame) {
        if (peer != session) return;
        if (study != null) {
            if (Wire.isReviewPage(frame)) {
                if (sessionSupported) {
                    menuReply = frame;
                    notifyAll();
                }
                return;
            }
            Wire.StudyScroll scroll;
            Wire.TextFrame text;
            try {
                scroll = Wire.readStudyScroll(frame);
                text = Wire.readTextFrame(frame);
            } catch (IOException malformed) {
                return;
            }
            if (scroll != null) {
                if (acknowledged && !used && active.token == scroll.tag.token
                        && active.mask == scroll.tag.mask && pending.size() < MAX_QUEUED_MOVES) {
                    pending.addLast(frame);
                    notifyAll();
                }
                return;
            }
            if (text != null && (text.saved || text.tag.mask == Wire.SAVE_QUESTION_MASK) && !saveSupported) return;
            if (text != null && text.session && !sessionSupported) return;
            if (text != null && !historySupported && (Wire.historyMask(text.tag.mask)
                    || (text.saved && text.tag.mask == Wire.SAVE_QUESTION_MASK))) return;
            activeNativeText = text != null && text.tag.token != 0;
            Wire.StudyTag tag = text != null ? text.tag : Wire.studyTag(frame);
            if (active.token != tag.token || active.mask != tag.mask) {
                active = tag;
                acknowledged = false;
                used = false;
            }
        }
        pending.clear();
        pending.addLast(frame);
        notifyAll();
    }

    private void serve() {
        try (BluetoothServerSocket incoming =
                     adapter.listenUsingRfcommWithServiceRecord("WristScreen", Wire.UUID)) {
            synchronized (this) {
                if (closed) return;
                server = incoming;
            }
            // Keep the SDP record available while the watch is displaying frames or reconnecting.
            while (true) acceptPeer(incoming.accept());
        } catch (SecurityException denied) {
            finish("블루투스 권한이 필요해요.");
        } catch (IOException failure) {
            finish("블루투스 공유를 중지했습니다. 연결 상태를 확인하고 다시 시작하세요.");
        }
    }

    private void acceptPeer(BluetoothSocket client) {
        boolean accepted = false;
        try {
            BluetoothDevice remote = client.getRemoteDevice();
            if (!remote.getAddress().equalsIgnoreCase(allowedAddress)
                    || remote.getBondState() != BluetoothDevice.BOND_BONDED) return;
            String name = remote.getName();
            BluetoothSocket previous;
            synchronized (this) {
                if (closed) return;
                previous = peer;
                peer = client;
                active = Wire.PLAIN;
                activeNativeText = false;
                undoSupported = false;
                saveSupported = false;
                historySupported = false;
                sessionSupported = false;
                menuReply = null;
                acknowledged = false;
                used = false;
                pending.clear();
                accepted = true;
                notifyAll();
                // Serialize the notifications from accept, EOF, and write failures in session order.
                if (previous != null) listener.onDisconnected();
                listener.onConnected(name == null ? "워치" : name, frame -> offer(client, frame));
            }
            closeQuietly(previous);
            new Thread(() -> watchForDisconnect(client), "WristScreen-Peer").start();
            new Thread(() -> writeFrames(client), "WristScreen-Writer").start();
        } catch (SecurityException denied) {
            finish("블루투스 권한이 필요해요.");
        } finally {
            if (!accepted) closeQuietly(client);
        }
    }

    private void writeFrames(BluetoothSocket client) {
        try {
            OutputStream output = client.getOutputStream();
            while (true) {
                byte[] frame;
                synchronized (this) {
                    while (peer == client && pending.isEmpty() && menuReply == null) wait();
                    if (peer != client) return;
                    if (!pending.isEmpty()) frame = pending.removeFirst();
                    else {
                        frame = menuReply;
                        menuReply = null;
                    }
                }
                Wire.writeFrame(output, frame);
            }
        } catch (IOException lostLink) {
            // Closing the peer wakes a blocked write.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            disconnect(client);
        }
    }

    private void watchForDisconnect(BluetoothSocket client) {
        try {
            InputStream input = client.getInputStream();
            if (study == null) {
                // Ordinary screen sharing is one-way. EOF or unexpected incoming bytes close it.
                input.read();
            } else {
                while (true) {
                    Wire.StudyInput command = Wire.readStudyInput(input);
                    synchronized (this) {
                        if (peer != client) return;
                        if (command.requestId > 0) {
                            if (sessionSupported) study.onStudyPage(command.requestId, command.kind, command.offset);
                            continue;
                        }
                        if (command.action == Wire.ACK && command.token != active.token
                                && (command.token == Wire.UNDO_CAPABILITY_TOKEN
                                || command.token == Wire.SAVE_CAPABILITY_TOKEN
                                || command.token == Wire.HISTORY_CAPABILITY_TOKEN
                                || command.token == Wire.SESSION_CAPABILITY_TOKEN)) {
                            if (activeNativeText && !acknowledged && !used) {
                                if (command.token == Wire.UNDO_CAPABILITY_TOKEN && !undoSupported) {
                                    undoSupported = true;
                                    study.onUndoSupported();
                                } else if (command.token == Wire.SAVE_CAPABILITY_TOKEN && undoSupported && !saveSupported) {
                                    saveSupported = true;
                                    study.onSaveSupported();
                                } else if (command.token == Wire.HISTORY_CAPABILITY_TOKEN && saveSupported && !historySupported) {
                                    historySupported = true;
                                    study.onHistorySupported();
                                } else if (command.token == Wire.SESSION_CAPABILITY_TOKEN && historySupported && !sessionSupported) {
                                    sessionSupported = true;
                                    study.onSessionSupported();
                                }
                            }
                            continue;
                        }
                        if (command.token != active.token || used) continue;
                        if (command.action == Wire.ACK) {
                            if (!acknowledged) study.onStudyAck(active.token);
                            acknowledged = true;
                        } else if (command.action == Wire.HIDDEN) {
                            if (acknowledged) {
                                acknowledged = false;
                                pending.clear();
                                study.onStudyAck(0);
                            }
                        } else if (acknowledged && (active.mask & (1 << command.action)) != 0) {
                            used = true;
                            pending.clear();
                            study.onStudyAction(active.token, command.action);
                        }
                    }
                }
            }
        } catch (IOException lostLink) {
            // Local close or a lost remote also wakes this reader.
        } finally {
            disconnect(client);
        }
    }

    private void disconnect(BluetoothSocket client) {
        synchronized (this) {
            if (peer != client) return;
            peer = null;
            pending.clear();
            menuReply = null;
            notifyAll();
            listener.onDisconnected();
        }
        closeQuietly(client);
    }

    @Override public void close() {
        finish(null);
    }

    private void finish(String reason) {
        BluetoothServerSocket listening;
        BluetoothSocket connected;
        synchronized (this) {
            if (closed) return;
            closed = true;
            listening = server;
            connected = peer;
            server = null;
            peer = null;
            pending.clear();
            menuReply = null;
            notifyAll();
        }
        closeQuietly(listening);
        closeQuietly(connected);
        if (reason != null) listener.onClosed(reason);
    }

    private static void closeQuietly(Closeable handle) {
        if (handle == null) return;
        try {
            handle.close();
        } catch (IOException ignored) {
            // A concurrent local close or a remote disconnect may already have closed it.
        }
    }
}
