# USB storage

Use Android's mounted removable volumes from Virtual root when Android supports the
filesystem. If Android cannot mount a USB drive, open **Virtual root → Raw USB
drives** and select its entry. Android can ask for permission to communicate with
the USB device. Folder sends SCSI commands over USB and passes its fixed-size
random-access device to the existing Vault partition and filesystem readers.
Files can be browsed and copied out directly without creating a whole disk image.

## Write access

Every newly attached drive is locked against writes. Tap its lock button in
Raw USB drives, read the data-loss warning, and explicitly unlock it to enable
writes for that attachment. Vault still checks whether the selected filesystem
supports the requested mutation. Direct-device writes are in-place operations,
not transactional image replacements. They cannot resize the physical disk and
must not run concurrently with another operating system's filesystem driver.
The USB interface is held exclusively while unlocked. Locking is refused while
a writable handle is active; disconnecting revokes the unlock. A new process or
attachment starts locked. An I/O failure also revokes write access and closes the device session.

## Transport and limitations

- Android USB host mode, SCSI transparent mass storage over Bulk-Only Transport,
  logical unit zero. UAS-only, non-SCSI, and other USB device types are outside
  this implementation.
- Capacity is queried using READ CAPACITY 10 or 16. Vault currently requires 512-byte logical sectors for partition offsets. Reads and writes use aligned
  sector commands with bounded buffers; partial-sector writes preserve the rest
  of the sector. Vault retains its own filesystem and partition format limits.
- The provider attempts a non-forced exclusive claim first. It may detach the
  kernel driver only when Android reports no mounted removable volumes.
  Android does not provide a reliable public mapping between a USB device and
  a mounted volume, so a mounted SD card can also prevent that fallback.
  Eject mounted storage through Android before using direct drive access.
- A USB SD-card reader uses the same path. A built-in SD slot is not an Android
  USB host device; its native mounted volume and SAF access remain available.
- Filesystem writes use Vault's existing supported in-place methods, with
  no whole-disk staging or transactional rollback. Disconnects or interrupted
  writes can cause data loss. Hardware and filesystem combinations require
  on-device validation before relying on write support.
