package com.vagell.kv4pht.radio;

import static org.junit.Assert.*;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.vagell.kv4pht.R;
import com.vagell.kv4pht.firmware.FirmwareUtils;

import java.io.InputStream;
import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.zip.InflaterInputStream;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBluetoothGatt;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 32)
public class BleFirmwareUpdaterTest {
    @Test public void serviceRequiresCapabilityAndCancelsBeforeReboot() throws Exception {
        checkServiceCleanup(true);
    }

    @Test public void successReleasesConnectionForNormalPolling() throws Exception {
        checkServiceCleanup(false);
    }

    private void checkServiceCleanup(boolean cancel) throws Exception {
        RadioAudioService service = Robolectric.buildService(RadioAudioService.class).get();
        BleKissRadioTransport radio = new BleKissRadioTransport(service, new Handler(Looper.getMainLooper()));
        BluetoothGatt g = ShadowBluetoothGatt.newInstance(
                BluetoothAdapter.getDefaultAdapter().getRemoteDevice("02:00:00:00:00:01"));
        ReflectionHelpers.setField(radio, "gatt", g);
        ReflectionHelpers.setField(radio, "ready", true);
        ReflectionHelpers.setField(radio, "txCharacteristic", new BluetoothGattCharacteristic(
                UUID.randomUUID(), BluetoothGattCharacteristic.PROPERTY_WRITE, 0));
        ReflectionHelpers.setField(service, "activeTransport", new java.util.concurrent.atomic.AtomicReference<>(radio));
        assertFalse(service.canFlashFirmware());
        Protocol.Hello hello = Protocol.Hello.builder().version(Protocol.FirmwareVersion.builder()
                .ver((short) 18).hasBleOta(true).build()).build();
        ReflectionHelpers.callInstanceMethod(service, "handleHelloReceived",
                ReflectionHelpers.ClassParameter.from(java.util.Optional.class, java.util.Optional.of(hello)));
        assertTrue(service.canFlashFirmware());
        assertFalse(service.shouldFlashNvsConfig());
        service.setMode(RadioMode.FLASHING);
        boolean[] completed = {false};
        Future<?> task = service.flashFirmware(null, new FirmwareUtils.FirmwareCallback() {
            public void connectedToBootloader() { fail(); }
            public void reportProgress(int percent) { fail(); }
            public void doneFlashing(boolean success) { completed[0] = success; }
        });
        assertFalse(service.canFlashFirmware());
        if (cancel) {
            assertTrue(task.cancel(true));
        } else {
            BleFirmwareUpdater update = ReflectionHelpers.getField(service, "bleUpdate");
            update.result.complete(true);
        }
        assertEquals(!cancel, completed[0]);
        assertFalse(service.isBleFirmwareUpdate());
        java.util.concurrent.ExecutorService worker = ReflectionHelpers.getField(service, "firmwareExecutor");
        worker.shutdown();
        assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(RadioMode.STARTUP, service.getMode());
        assertFalse(service.hasActiveConnection());
    }

    @Test public void capabilityAndPayloadFreeBootFrame() {
        ByteBuffer version = ByteBuffer.allocate(17);
        assertFalse(Protocol.FirmwareVersion.from(version, 0, 17).get().isHasBleOta());
        version.put(16, (byte) 0x80);
        assertTrue(Protocol.FirmwareVersion.from(version, 0, 17).get().isHasBleOta());
        byte[] expected = {(byte) 0xc0, 6, 'K', 'V', '4', 'P', 1, 16, (byte) 0xc0};
        java.util.List<byte[]> frames = new java.util.ArrayList<>();
        new Protocol.Sender(frames::add).bootToOta();
        assertArrayEquals(expected, frames.get(0));
    }

    @Test public void compressedImageInflatesToOnlyTheBundledApp() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        byte[] compressed = FirmwareUtils.compressedApp(context);
        assertEquals(0x78, compressed[0]);
        try (InputStream raw = context.getResources().openRawResource(R.raw.firmware_v19);
             InputStream inflated = new InflaterInputStream(new ByteArrayInputStream(compressed))) {
            assertArrayEquals(raw.readAllBytes(), inflated.readAllBytes());
        }
    }

    @Test public void startAndSectorCrcMatchBleOtaAndFitAtt() {
        byte[] start = BleFirmwareUpdater.commandPacket(1, 0x123456);
        assertEquals(0xe7b1, ByteBuffer.wrap(start).order(ByteOrder.LITTLE_ENDIAN).getShort(18) & 65535);
        byte[] sample = "123456789".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        assertEquals(0x31c3, BleFirmwareUpdater.crc(sample, 0, 9));
        for (int payload : new int[]{17, 179, 241, 509}) {
            byte[] image = new byte[4096 + payload];
            new java.util.Random(1).nextBytes(image);
            int offset = 0;
            for (int sector = 0; sector < 2; sector++) {
                for (int seq = 0; ; seq++) {
                    byte[] packet = BleFirmwareUpdater.dataPacket(image, sector, offset, seq, payload);
                    assertTrue(packet.length <= payload + 3);
                    ByteBuffer b = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN);
                    assertEquals(sector, b.getShort());
                    boolean last = b.get() == -1;
                    if (!last) assertEquals(seq, packet[2] & 255);
                    while (b.remaining() > (last ? 2 : 0)) assertEquals(image[offset++], b.get());
                    if (last) {
                        int first = sector * 4096;
                        assertEquals(BleFirmwareUpdater.crc(image, first, offset - first), b.getShort());
                        break;
                    }
                }
            }
            assertEquals(image.length, offset);
        }
    }

    @Test public void transferRetriesBadSectorAndSucceedsOnStopAckBeforeWriteCallback() {
        exerciseTransfer(false);
    }

    @Test public void missingSectorAckFailsWithoutRetransmitting() {
        exerciseTransfer(true);
    }

    private void exerciseTransfer(boolean dropAck) {
        Handler handler = new Handler(Looper.getMainLooper());
        int[] progress = {-1};
        BleFirmwareUpdater ota = new BleFirmwareUpdater(handler, new FirmwareUtils.FirmwareCallback() {
            public void connectedToBootloader() { progress[0] = 0; }
            public void reportProgress(int percent) { progress[0] = percent; }
            public void doneFlashing(boolean success) { fail(); }
        });
        BluetoothGatt g = ShadowBluetoothGatt.newInstance(
                BluetoothAdapter.getDefaultAdapter().getRemoteDevice("02:00:00:00:00:01"));
        BluetoothGattService service = new BluetoothGattService(
                ReflectionHelpers.getStaticField(BleFirmwareUpdater.class, "SERVICE"), 0);
        BluetoothGattCharacteristic cmd = characteristic(service, "COMMAND");
        BluetoothGattCharacteristic data = characteristic(service, "DATA");
        ShadowBluetoothGatt shadow = Shadows.shadowOf(g);
        shadow.addDiscoverableService(service);
        shadow.allowCharacteristicNotification(cmd);
        shadow.allowCharacteristicNotification(data);
        shadow.setGattCallback(new BluetoothGattCallback() {});
        assertTrue(g.discoverServices());
        ReflectionHelpers.setField(ota, "gatt", g);
        ota.start(new byte[4097], new Protocol.Sender(bytes -> {}));
        ota.onServicesDiscovered(g, 0);
        ota.onMtuChanged(g, 517, 0);
        ota.onDescriptorWrite(g, cmd.getDescriptor(BleKissRadioTransport.CCCD_UUID), 0);
        ota.onDescriptorWrite(g, data.getDescriptor(BleKissRadioTransport.CCCD_UUID), 0);
        assertEquals(0, progress[0]);
        ota.onCharacteristicChanged(g, cmd, BleFirmwareUpdater.commandPacket(3, 1));
        ota.onCharacteristicWrite(g, cmd, 0);
        for (int status : new int[]{1, 0}) {
            assertEquals(0, data.getValue()[2]);
            for (int i = 0; i < 9; i++) ota.onCharacteristicWrite(g, data, 0);
            if (dropAck) {
                Shadows.shadowOf(Looper.getMainLooper()).idleFor(15, TimeUnit.SECONDS);
                assertFalse(ota.result.getNow(true));
                assertEquals(0xff, data.getValue()[2] & 255);
                ota.close();
                return;
            }
            ota.onCharacteristicChanged(g, data, BleFirmwareUpdater.commandPacket(0, status));
        }
        assertEquals(99, progress[0]);
        ota.onCharacteristicWrite(g, data, 0);
        ota.onCharacteristicChanged(g, data, BleFirmwareUpdater.commandPacket(1, 0));
        assertEquals(100, progress[0]);
        assertArrayEquals(BleFirmwareUpdater.commandPacket(2, 0), cmd.getValue());
        byte[] corrupt = BleFirmwareUpdater.commandPacket(3, 2);
        corrupt[18] ^= 1;
        ota.onCharacteristicChanged(g, cmd, corrupt);
        ota.onCharacteristicChanged(g, cmd, BleFirmwareUpdater.commandPacket(3, 1));
        assertFalse(ota.result.isDone());
        ota.onCharacteristicChanged(g, cmd, BleFirmwareUpdater.commandPacket(3, 2));
        assertTrue(ota.result.getNow(false));
        ota.close();
        ota.onConnectionStateChange(g, 133, android.bluetooth.BluetoothProfile.STATE_DISCONNECTED);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(25, TimeUnit.SECONDS);
        assertTrue(ota.result.join());
    }

    private BluetoothGattCharacteristic characteristic(BluetoothGattService service, String field) {
        UUID uuid = ReflectionHelpers.getStaticField(BleFirmwareUpdater.class, field);
        BluetoothGattCharacteristic c = new BluetoothGattCharacteristic(uuid,
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE |
                BluetoothGattCharacteristic.PROPERTY_NOTIFY, BluetoothGattCharacteristic.PERMISSION_WRITE);
        c.addDescriptor(new BluetoothGattDescriptor(BleKissRadioTransport.CCCD_UUID,
                BluetoothGattDescriptor.PERMISSION_WRITE));
        service.addCharacteristic(c);
        return c;
    }
}
