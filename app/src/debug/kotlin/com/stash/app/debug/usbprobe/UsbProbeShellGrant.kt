package com.stash.app.debug.usbprobe

import android.hardware.usb.UsbDevice
import android.os.Bundle
import android.os.IBinder
import java.lang.reflect.InvocationTargetException

/**
 * DEBUG BUILDS ONLY (app/src/debug). NOT run by the app: a small program for the adb shell, started with
 * `app_process` from the debug APK, that grants the debug app the USB permission for a DAC without anybody tapping
 * the system's dialog. For a phone whose screen cannot be touched. `core/usbaudio/README.md` has the adb line.
 *
 * How: the shell user holds `android.permission.MANAGE_USB` (frameworks/base packages/Shell/AndroidManifest.xml),
 * and that is all `UsbService.grantDevicePermission(UsbDevice, uid)` asks of its caller: the same call the system's
 * own dialog makes when "OK" is tapped. The grant lasts until the DAC is unplugged. With `--always` it also makes
 * the package the device's default handler (`setDevicePackage`, the dialog's "always" box), which only does
 * something when the probe's attach alias is enabled.
 *
 * Both calls are hidden from apps and are reached here by name, which a program started by the shell may do. The
 * grant has worked on a Pixel 5 with Android 14 (2026-12-21); `--always` has not been tried. If a name or a signature
 * differs on another version, this prints which and ends, and nothing is granted.
 *
 * It waits for DACs (a USB device with an audio streaming interface) and grants each one as it appears, until
 * `--wait` seconds have passed, so it can be started before the cable is moved from the PC to the DAC.
 */
object UsbProbeShellGrant {
    @JvmStatic
    fun main(args: Array<String>) {
        var packageName: String? = null
        var uid: Int? = null
        var waitSeconds = 900L
        var always = false
        var i = 0
        while (i < args.size) {
            when (val arg = args[i]) {
                "--uid" -> uid = args.getOrNull(++i)?.toIntOrNull()
                "--wait" -> waitSeconds = args.getOrNull(++i)?.toLongOrNull() ?: waitSeconds
                "--always" -> always = true
                else -> packageName = arg
            }
            i += 1
        }
        if (packageName == null) {
            println("usage: UsbProbeShellGrant <package> [--uid N] [--wait seconds] [--always]")
            return
        }
        try {
            run(packageName, uid, waitSeconds, always)
        } catch (e: InvocationTargetException) {
            println("FAILED: ${e.targetException}")
        } catch (e: Throwable) {
            println("FAILED: $e")
        }
    }

    private fun run(packageName: String, givenUid: Int?, waitSeconds: Long, always: Boolean) {
        val usb = service("usb", "android.hardware.usb.IUsbManager")
        val uid = givenUid ?: packageUid(packageName)
        println("granting USB audio devices to $packageName (uid $uid) for $waitSeconds s" + if (always) ", as its default handler too" else "")
        val list = usb.javaClass.getMethod("getDeviceList", Bundle::class.java)
        val grant = usb.javaClass.getMethod("grantDevicePermission", UsbDevice::class.java, Int::class.javaPrimitiveType)
        val granted = HashSet<String>()
        val deadline = System.nanoTime() + waitSeconds * 1_000_000_000L
        while (System.nanoTime() < deadline) {
            val bundle = Bundle()
            list.invoke(usb, bundle)
            bundle.classLoader = UsbDevice::class.java.classLoader
            val names = bundle.keySet().toSet()
            // A DAC that left and comes back under the same name is granted again.
            granted.retainAll(names)
            for (name in names) {
                @Suppress("DEPRECATION")
                val device = bundle.getParcelable<UsbDevice>(name) ?: continue
                if (name in granted || !isDac(device)) continue
                grant.invoke(usb, device, uid)
                println("granted ${device.deviceName} (${"%04x:%04x".format(device.vendorId, device.productId)} ${device.productName}) to uid $uid")
                if (always) {
                    usb.javaClass.getMethod("setDevicePackage", UsbDevice::class.java, String::class.java, Int::class.javaPrimitiveType)
                        .invoke(usb, device, packageName, uid / 100_000)
                    println("$packageName is now the default handler of that device")
                }
                granted += name
            }
            Thread.sleep(300)
        }
        println("done: ${waitSeconds}s have passed")
    }

    private fun isDac(device: UsbDevice): Boolean =
        ProbePlan.hasAudioStreaming((0 until device.interfaceCount).map { device.getInterface(it).let { i -> i.interfaceClass to i.interfaceSubclass } })

    /** A system service by name, as its binder interface. */
    private fun service(name: String, interfaceName: String): Any {
        val binder = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, name)
            ?: error("the system has no service named $name")
        return Class.forName("$interfaceName\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            ?: error("the service $name is not a $interfaceName")
    }

    /** The package's uid for the first user. Android 13 and later take the flags as a long, older versions as an int. */
    private fun packageUid(packageName: String): Int {
        val packages = service("package", "android.content.pm.IPackageManager")
        val method = packages.javaClass.methods.firstOrNull { it.name == "getPackageUid" && it.parameterTypes.size == 3 }
            ?: error("IPackageManager has no getPackageUid(name, flags, user): pass --uid")
        val flags: Any = if (method.parameterTypes[1] == Long::class.javaPrimitiveType) 0L else 0
        val uid = method.invoke(packages, packageName, flags, 0) as Int
        check(uid > 0) { "the package $packageName is not installed" }
        return uid
    }
}
