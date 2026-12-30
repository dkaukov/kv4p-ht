package com.vagell.kv4pht.radio;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.Handler;
import android.util.Log;

import com.vagell.kv4pht.firmware.FirmwareUtils;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

// gb88/BLEOTA v1.0.7. connectGatt dispatches all callbacks on the service handler.
@SuppressLint("MissingPermission")
@SuppressWarnings("deprecation")
final class BleFirmwareUpdater extends BluetoothGattCallback {
    private static final UUID SERVICE = UUID.fromString("00008018-0000-1000-8000-00805f9b34fb");
    private static final UUID DATA = UUID.fromString("00008020-0000-1000-8000-00805f9b34fb");
    private static final UUID COMMAND = UUID.fromString("00008022-0000-1000-8000-00805f9b34fb");
    private static final int START = 1, STOP = 2, SECTOR = 4096;
    final CompletableFuture<Boolean> result = new CompletableFuture<>();
    private final Handler handler;
    private final FirmwareUtils.FirmwareCallback callback;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic command, data;
    private byte[] image;
    private int payload, sector, offset, sequence, retries;
    private int pendingCommand = START;
    private boolean writing;
    private Runnable pendingAck;
    private final Runnable timeout = () -> {
        if (pendingCommand == 0 && !writing && offset == sectorEnd()) acknowledged(1);
        else fail("timeout");
    };

    BleFirmwareUpdater(Handler handler, FirmwareUtils.FirmwareCallback callback) {
        this.handler = handler;
        this.callback = callback;
    }

    void start(byte[] compressed, Protocol.Sender sender) {
        image = compressed;
        armTimeout(10000);
        sender.bootToOta();
    }

    void connect(Context context, BluetoothDevice device) {
        armTimeout(25000);
        handler.postDelayed(() -> {
            if (result.isDone()) return;
            try {
                gatt = device.connectGatt(context, false, this, BluetoothDevice.TRANSPORT_LE,
                        BluetoothDevice.PHY_LE_1M_MASK, handler);
                if (gatt == null) fail("connect");
            } catch (SecurityException e) {
                fail("Bluetooth permission");
            }
        }, 1500);
    }

    private void armTimeout(int ms) {
        handler.removeCallbacks(timeout);
        handler.postDelayed(timeout, ms);
    }

    void close() {
        handler.removeCallbacks(timeout);
        if (gatt != null) {
            try { gatt.close(); } catch (SecurityException ignored) { }
            gatt = null;
        }
    }

    private void fail(String reason) {
        Log.w("BLEOTA", reason + " at sector " + sector);
        result.complete(false);
    }

    @Override public void onConnectionStateChange(BluetoothGatt g, int status, int state) {
        if (g != gatt) return;
        if (status != 0 || state != BluetoothProfile.STATE_CONNECTED) {
            fail("disconnected " + status);
            return;
        }
        g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
        if (!g.discoverServices()) fail("discovery");
    }

    @Override public void onServicesDiscovered(BluetoothGatt g, int status) {
        if (g != gatt) return;
        BluetoothGattService service = g.getService(SERVICE);
        if (status != 0 || service == null) {
            fail("OTA service unavailable");
            return;
        }
        command = service.getCharacteristic(COMMAND);
        data = service.getCharacteristic(DATA);
        if (command == null || data == null || !g.requestMtu(517)) fail("characteristics or MTU");
    }

    @Override public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
        if (g != gatt || payload != 0 || command == null) return;
        if (status != 0 || mtu < 23) {
            fail("MTU");
            return;
        }
        payload = Math.min(512, mtu - 3) - 3; // ATT overhead and BLEOTA header
        subscribe(command);
    }

    private void subscribe(BluetoothGattCharacteristic c) {
        BluetoothGattDescriptor d = c.getDescriptor(BleKissRadioTransport.CCCD_UUID);
        if (d == null || !gatt.setCharacteristicNotification(c, true)
                || !d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                || !gatt.writeDescriptor(d)) fail("subscribe");
    }

    @Override public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
        if (g != gatt) return;
        if (status != 0) fail("CCCD " + status);
        else if (d.getCharacteristic() == command) subscribe(data);
        else {
            callback.connectedToBootloader();
            write(command, commandPacket(START, image.length));
        }
    }

    private void write(BluetoothGattCharacteristic c, byte[] bytes) {
        writing = true;
        c.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
        c.setValue(bytes);
        if (!gatt.writeCharacteristic(c)) fail("write rejected");
    }

    @Override public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
        if (g != gatt) return;
        writing = false;
        if (status != 0) fail("write " + status);
        else if (pendingAck != null) {
            Runnable ack = pendingAck;
            pendingAck = null;
            ack.run();
        } else if (c == data && offset < sectorEnd()) sendPacket();
    }

    private int sectorEnd() {
        return Math.min(image.length, (sector + 1) * SECTOR);
    }

    private void sendPacket() {
        byte[] packet = dataPacket(image, sector, offset, sequence++, payload);
        offset += packet.length - (packet[2] == -1 ? 5 : 3);
        write(data, packet);
    }

    @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
        onCharacteristicChanged(g, c, c.getValue());
    }

    @Override public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
        if (g != gatt || value == null || value.length != 20) return;
        ByteBuffer ack = ByteBuffer.wrap(value).order(ByteOrder.LITTLE_ENDIAN);
        if (ack.getShort(18) != crc(value, 0, 18)) return;
        boolean cmd = pendingCommand != 0;
        if (cmd ? c != command || ack.getShort(0) != 3 || ack.getShort(2) != pendingCommand
                : c != data || ack.getShort(0) != sector || offset != sectorEnd()) return;
        int status = ack.getShort(cmd ? 4 : 2);
        // A notification can arrive before Android reports the last write complete.
        if (pendingCommand == STOP) result.complete(status == 0);
        else if (writing) pendingAck = () -> acknowledged(status);
        else acknowledged(status);
    }

    private void acknowledged(int status) {
        if (status != 0) {
            if (pendingCommand != 0 || status != 1 || ++retries > 2) {
                fail("NACK " + status);
                return;
            }
        } else if (pendingCommand == START) {
            pendingCommand = 0;
        } else {
            callback.reportProgress(offset * 100 / image.length);
            sector++;
            retries = 0;
        }
        armTimeout(15000);
        offset = sector * SECTOR;
        sequence = 0;
        if (offset < image.length) sendPacket();
        else {
            pendingCommand = STOP;
            write(command, commandPacket(STOP, 0));
        }
    }

    static byte[] commandPacket(int id, int size) {
        ByteBuffer b = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
        b.putShort((short) id).putInt(size);
        b.putShort(18, crc(b.array(), 0, 18));
        return b.array();
    }

    static byte[] dataPacket(byte[] image, int sector, int offset, int sequence, int payload) {
        int start = sector * SECTOR;
        int end = Math.min(image.length, start + SECTOR);
        int remaining = end - offset;
        boolean last = remaining + 2 <= payload;
        // Leave at least one byte for the final packet with the sector CRC.
        int count = last ? remaining : Math.min(payload, remaining - 1);
        ByteBuffer b = ByteBuffer.allocate(count + (last ? 5 : 3)).order(ByteOrder.LITTLE_ENDIAN);
        b.putShort((short) sector).put((byte) (last ? 0xff : sequence)).put(image, offset, count);
        if (last) b.putShort(crc(image, start, end - start));
        return b.array();
    }

    static short crc(byte[] bytes, int start, int length) {
        int crc = 0;
        for (int i = start; i < start + length; i++) {
            crc ^= (bytes[i] & 255) << 8;
            for (int j = 0; j < 8; j++) {
                crc = (crc << 1) ^ ((crc & 0x8000) != 0 ? 0x1021 : 0);
            }
        }
        return (short) crc;
    }
}
