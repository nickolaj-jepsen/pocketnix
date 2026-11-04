package dev.nickolaj.pocketnix.engine.avf

import android.content.ContextWrapper
import android.os.DeadObjectException
import android.os.ParcelFileDescriptor
import dev.nickolaj.pocketnix.engine.avf.fake15.World15
import dev.nickolaj.pocketnix.engine.avf.fake17.CustomMemoryBackingFile
import dev.nickolaj.pocketnix.engine.avf.fake17.VirtualMachine
import dev.nickolaj.pocketnix.engine.avf.fake17.VirtualMachine16
import dev.nickolaj.pocketnix.engine.avf.fake17.VirtualMachineConfig
import dev.nickolaj.pocketnix.engine.avf.fake17.VirtualMachineCustomImageConfig
import dev.nickolaj.pocketnix.engine.avf.fake17.VirtualMachineException
import dev.nickolaj.pocketnix.engine.avf.fake17.VirtualMachineManager
import dev.nickolaj.pocketnix.engine.avf.fake17.World
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The seam's reflection, over stand-ins with the shape of each release: what it can only otherwise learn on a phone. */
class ReflectivePlatformTest {
    private val manager = VirtualMachineManager()
    private val context = object : ContextWrapper(null) {
        override fun getPackageName() = "dev.nickolaj.pocketnix.test"
    }
    private val services: (Class<*>) -> Any? = { if (it == VirtualMachineManager::class.java) manager else null }

    private val fake17 = "dev.nickolaj.pocketnix.engine.avf.fake17"
    private val fake15 = "dev.nickolaj.pocketnix.engine.avf.fake15"

    private fun name17(name: String): String = when {
        name == "android.system.virtualizationservice.VirtualMachineConfig" -> "$fake17.VirtualMachineConfigParcel"
        name.startsWith("android.system.virtualizationservice.") -> "$fake17.${name.substringAfterLast('.')}"
        name.startsWith("android.system.virtualmachine.") -> "$fake17.${name.substringAfterLast('.')}"
        else -> name
    }

    private val classes17 = ClassSource { name -> runCatching { Class.forName(name17(name)) }.getOrNull() }

    /** Android 15's: its builders and no backing-file class. */
    private val classes15 = ClassSource { name ->
        val short = name.substringAfterLast('.')
        when {
            (short.startsWith("VirtualMachineConfig") && name.startsWith("android.system.virtualmachine.")) || short.startsWith("VirtualMachineCustomImageConfig") ->
                if ("AudioConfig" in short) null else runCatching { Class.forName("$fake15.$short") }.getOrNull()

            short == "CustomMemoryBackingFile" -> null

            else -> classes17.find(name)
        }
    }

    private val nothing = ClassSource { null }

    private val platform = ReflectivePlatform(context, classes17, services)

    private fun spec(
        gpu: GpuChoice = GpuChoice.NONE,
        network: Boolean = false,
        audio: Boolean = false,
        balloon: Boolean = true,
        cpus: Boolean = true,
        memoryMb: Int = 1024
    ) = VmSpec("pocketnix", AvfEngine.UBOOT, "/data/disk.img", memoryMb, cpus, network, gpu, audio, balloon)

    @Before
    fun clean() {
        World.reset()
        World15.network = null
    }

    private fun AvfManager.openVm(spec: VmSpec = spec()) = open(spec)

    private fun manager() = platform.manager()!!

    private val config get() = World.lastConfig!!

    private val image get() = config.image.builder

    private val descriptor = ParcelFileDescriptor(null as ParcelFileDescriptor?)

    private fun backing(memoryMb: Int = 1024, carried: () -> Unit = {}) = GuestRamBacking(descriptor, 0x8000_0000L, memoryMb.toLong() shl 20, memoryMb, carried)

    // Inspection.

    @Test
    fun aPhoneWithoutTheClassesIsAbsentAndItsCapabilitiesAreLeftAlone() {
        val phone = ReflectivePlatform(context, nothing, services).inspect()
        assertFalse(phone.manager)
        assertFalse(phone.canBoot)
        assertEquals(AvfEngine.CAPABILITIES, phone.narrow(AvfEngine.CAPABILITIES))
    }

    @Test
    fun androidSeventeenHasItAll() {
        val phone = platform.inspect()
        assertTrue(phone.canBoot)
        assertTrue(phone.rawConfigBinder)
        assertTrue(phone.autoMemoryBalloon)
        assertTrue(phone.audio)
        assertEquals(NetworkApi.CUSTOM_BUILDER, phone.network)
        assertEquals(List(5) { Boolean::class.javaObjectType }, phone.gpuFlagTypes)
        assertEquals(AvfEngine.CAPABILITIES, phone.narrow(AvfEngine.CAPABILITIES))
    }

    @Test
    fun androidFifteenLacksWhatItLacks() {
        val phone = ReflectivePlatform(context, classes15, services).inspect()
        assertTrue(phone.canBoot)
        assertEquals(NetworkApi.OUTER_BUILDER, phone.network)
        assertFalse(phone.autoMemoryBalloon)
        assertFalse(phone.audio)
        assertFalse(phone.rawConfigBinder)
        val narrowed = phone.narrow(AvfEngine.CAPABILITIES)
        assertFalse(narrowed.sound)
        assertFalse(narrowed.reclaim)
        assertNull(narrowed.guestRam)
    }

    @Test
    fun androidFourteenHasAManagerAndNoCustomImage() {
        val fourteen = ClassSource { if ("CustomImage" in it) null else classes17.find(it) }
        val phone = ReflectivePlatform(context, fourteen, services).inspect()
        assertTrue(phone.manager)
        assertFalse(phone.customImage)
        assertFalse(phone.canBoot)
        val failure = assertThrows(AvfMissing::class.java) { ReflectivePlatform(context, fourteen, services).manager()!!.open(spec()) }
        assertTrue(failure.message, "Android 15" in failure.message!!)
    }

    @Test
    fun aMissingFlagSetterIsReportedAsNoSuchSetterAndATypeAsItsType() {
        val types = ReflectivePlatform(context, classes15, services).inspect().gpuFlagTypes!!
        val primitive = Boolean::class.javaPrimitiveType
        assertEquals(listOf(primitive, primitive, primitive, null, primitive), types)
    }

    // The config.

    @Test
    fun theConfigIsNonProtectedFullDebugWithTheConsole() {
        manager().openVm(spec(memoryMb = 512, cpus = true))
        val b = config.builder
        assertEquals(false, b.protectedSet)
        assertEquals(1, b.debug)
        assertEquals(512L shl 20, b.memory)
        assertEquals(1, b.topology)
        assertTrue(b.captured)
        assertTrue(b.input)
        assertEquals("hvc0", b.device)
    }

    @Test
    fun oneCpuIsTheOneCpuTopology() {
        manager().openVm(spec(cpus = false))
        assertEquals(0, config.builder.topology)
    }

    @Test
    fun theBootModelIsUbootAndOneWritableDisk() {
        manager().openVm()
        assertEquals("pocketnix", image.name)
        assertEquals("/apex/com.android.virt/etc/u-boot.bin", image.bootloader)
        assertEquals(listOf("/data/disk.img"), image.disks)
        assertNull("the kernel is the image's", image.kernel)
    }

    @Test
    fun aGfxstreamConfigHasTheBackendFlagsAndContexts() {
        val vm = manager().openVm(spec(gpu = GpuChoice.GFXSTREAM))
        val gpu = image.gpu!!.builder
        assertEquals("gfxstream,fixed-blob-mapping=true,system-blob=true", gpu.backend)
        assertEquals(true, gpu.vulkan)
        assertEquals(true, gpu.surfaceless)
        assertEquals(false, gpu.egl)
        assertEquals(false, gpu.gles)
        assertEquals(false, gpu.glx)
        assertEquals(listOf("gfxstream-vulkan", "gfxstream-composer"), gpu.contexts!!.toList())
        assertEquals(GpuChoice.GFXSTREAM, vm.got.gpu)
    }

    @Test
    fun aTwoDConfigIsTheBackendAlone() {
        manager().openVm(spec(gpu = GpuChoice.TWO_D))
        val gpu = image.gpu!!.builder
        assertEquals("2d", gpu.backend)
        assertNull("what the table doesn't set stays AVF's", gpu.vulkan)
    }

    @Test
    fun noGpuIsNoGpuConfig() {
        val vm = manager().openVm(spec(gpu = GpuChoice.NONE))
        assertNull(image.gpu)
        assertEquals(GpuChoice.NONE, vm.got.gpu)
    }

    @Test
    fun aPrimitiveFlagTypeWorksAndAMissingOneIsSkipped() {
        val vm = ReflectivePlatform(context, classes15, services).manager()!!.open(spec(gpu = GpuChoice.GFXSTREAM))
        assertEquals("the others still set", GpuChoice.GFXSTREAM, vm.got.gpu)
    }

    @Test
    fun networkGoesThroughTheCustomBuilderOnSixteenUp() {
        val vm = manager().openVm(spec(network = true))
        assertEquals(true, image.network)
        assertTrue(vm.got.network)
    }

    @Test
    fun networkGoesThroughTheOuterBuilderOnFifteen() {
        val vm = ReflectivePlatform(context, classes15, services).manager()!!.open(spec(network = true))
        assertEquals(true, World15.network)
        assertTrue(vm.got.network)
    }

    @Test
    fun soundIsASpeakerWithNoMicrophone() {
        val vm = manager().openVm(spec(audio = true))
        val audio = image.audio!!.builder
        assertTrue(audio.speaker)
        assertEquals(false, audio.microphone)
        assertTrue(vm.got.audio)
    }

    @Test
    fun soundOnAPhoneWithoutItGoesOnWithout() {
        val vm = ReflectivePlatform(context, classes15, services).manager()!!.open(spec(audio = true))
        assertFalse(vm.got.audio)
    }

    @Test
    fun theBalloonFollowsTheSpec() {
        manager().openVm(spec(balloon = false))
        assertEquals(false, image.balloon)
        manager().openVm(spec(balloon = true))
        assertEquals(true, image.balloon)
    }

    // Stored VMs.

    @Test
    fun anIncompatibleConfigIsTheStoredVmsProblem() {
        World.stored = VirtualMachine(VirtualMachineConfig.Builder(context).setProtectedVm(false).build())
        World.refuseConfig = true
        assertThrows(StoredVmUnusable::class.java) { manager().openVm() }
    }

    @Test
    fun aMissingMethodDoesntLookLikeAnIncompatibleConfig() {
        val failure = assertThrows(AvfMissing::class.java) {
            // A custom builder without a build() of its own.
            val broken = ClassSource { n -> if (n.endsWith("CustomImageConfig\$Builder")) NoBuild::class.java else classes17.find(n) }
            ReflectivePlatform(context, broken, services).manager()!!.open(spec())
        }
        assertTrue(failure.message, "build" in failure.message!!)
    }

    @Test
    fun aMissingSetConfigIsMissingNotAnIncompatibleStoredVm() {
        World.noSetConfig = true
        val failure = assertThrows(AvfMissing::class.java) { manager().openVm() }
        assertTrue(failure.message, "setConfig" in failure.message!!)
    }

    class NoBuild {
        fun setName(v: String) = this

        fun setBootloaderPath(v: String) = this

        fun addDisk(v: VirtualMachineCustomImageConfig.Disk) = this
    }

    @Test
    fun aStoredVmThatWontLoadIsTheStoredVmsProblem() {
        World.loadFailure = VirtualMachineException("instance image missing")
        assertThrows(StoredVmUnusable::class.java) { manager().openVm() }
    }

    @Test
    fun aDeleteReachesThePlatform() {
        manager().delete("pocketnix")
        assertEquals(1, World.deletes)
    }

    // The callback and dialling.

    @Test
    fun theCallbackIsAnObjectTheFrameworkCanStoreAndCompare() {
        val vm = manager().openVm() as AvfVm
        vm.setCallback(object : AvfCallback {
            override fun onError(code: Int, message: String?) = Unit

            override fun onStopped(reason: Int) = Unit
        })
        val stored = (World.stored as VirtualMachine).storedCallback()!!
        assertTrue(stored == stored)
        assertFalse(stored == Any())
        assertNotNull(stored.hashCode())
        assertNotNull(stored.toString())
    }

    @Test
    fun callbacksArriveAndWhatTheyThrowStaysThere() {
        val vm = manager().openVm()
        var stopped = -100
        var error: String? = null
        vm.setCallback(object : AvfCallback {
            override fun onError(code: Int, message: String?) {
                error = message
            }

            override fun onStopped(reason: Int) {
                stopped = reason
                throw IllegalStateException("not on a platform thread")
            }
        })
        val proxy = (World.stored as VirtualMachine).storedCallback() as dev.nickolaj.pocketnix.engine.avf.fake17.VirtualMachineCallback
        proxy.onError(vm, 1, "why")
        proxy.onStopped(vm, 5)
        proxy.onGuestAgentRegistered(vm, null)
        proxy.onPayloadStarted(vm)
        assertEquals("why", error)
        assertEquals(5, stopped)
    }

    @Test
    fun aDialThatCantConnectIsAnIoException() {
        val vm = manager().openVm()
        assertThrows(IOException::class.java) { vm.connect(1024) }
    }

    // Guest RAM's field.

    @Test
    fun theFieldReachesVirtmgrFromTheBaseForAllOfRam() {
        val vm = manager().openVm()
        var told = false
        vm.run(backing(carried = { told = true }))
        val raw = World.created.single().getRawConfig()
        val file: CustomMemoryBackingFile = raw.customMemoryBackingFiles!!.single()
        assertEquals(0x8000_0000L, file.rangeStart)
        assertEquals(1024L shl 20, file.size)
        assertEquals(descriptor, file.file)
        assertTrue("backsVm once the config carries it", told)
    }

    @Test
    fun aRunWithoutItReachesVirtmgrUnalteredWhateverAnEarlierOneDid() {
        val vm = manager().openVm()
        vm.run(backing())
        World.stored = null
        val next = manager().openVm()
        next.run(null)
        assertEquals(emptyList<CustomMemoryBackingFile>(), World.created.last().getRawConfig().customMemoryBackingFiles!!.toList())
    }

    @Test
    fun theHolderGetsItsBinderBackWhenRunReturns() {
        val before = dev.nickolaj.pocketnix.engine.avf.fake17.VirtualizationService.getInstance().getBinder()
        manager().openVm().run(backing())
        val after = dev.nickolaj.pocketnix.engine.avf.fake17.VirtualizationService.getInstance().getBinder()
        assertTrue(before === after)
    }

    @Test
    fun aMemorySizeThatDisagreesCreatesNoVm() {
        val vm = manager().openVm(spec(memoryMb = 1024))
        var told = false
        assertThrows(GuestRamNotCarried::class.java) { vm.run(backing(memoryMb = 2048, carried = { told = true })) }
        assertEquals(0, World.created.size)
        assertFalse(told)
    }

    @Test
    fun aConfigOfTheWrongKindCreatesNoVm() {
        val vm = manager().openVm()
        val appVm = object : VirtualMachine(config) {
            override fun run() {
                val service = dev.nickolaj.pocketnix.engine.avf.fake17.VirtualizationService.getInstance()
                mVirtualizationService = service
                service.getBinder().createVm(dev.nickolaj.pocketnix.engine.avf.fake17.VirtualMachineConfigParcel.appConfig(), null, null, null, null)
            }
        }
        val tap = GuestRamTap(classes17)
        assertThrows(GuestRamNotCarried::class.java) { tap.run(appVm, backing(), { appVm.run() }, {}) }
        assertEquals(0, World.created.size)
        assertNotNull(vm)
    }

    @Test
    fun aFailureFromTheServiceComesOutAsItself() {
        val vm = manager().openVm()
        World.createFailure = java.lang.IllegalStateException("the service said no")
        val failure = assertThrows(IOException::class.java) { vm.run(backing()) }
        assertTrue(failure.message, "the service said no" in failure.message!!)
    }

    @Test
    fun aDeadServiceIsItsOwnThing() {
        val vm = manager().openVm()
        World.createFailure = RuntimeException(DeadObjectException())
        assertThrows(VmServiceDied::class.java) { vm.run(null) }
    }

    @Test
    fun aServiceReplacedBeforeRunIsNotCarriedAndTheVmDoesntStay() {
        val vm = manager().openVm()
        World.replaceServiceBeforeRun = true
        assertThrows(GuestRamNotCarried::class.java) { vm.run(backing()) }
        assertEquals("createVm went by on the new service", 1, World.created.size)
        assertEquals(VmStatus.STOPPED, vm.status())
    }

    @Test
    fun aDeadServiceLeftOnTheVmIsntWhatTheFieldGoesThrough() {
        val vm = manager().openVm()
        vm.run(null)
        // virtmgr dies and the VM keeps its old holder: `run` will use a new one, from `getInstance`.
        World.deadBinder = dev.nickolaj.pocketnix.engine.avf.fake17.VirtualizationService.getInstance().getBinder()
        World.service = null
        vm.run(backing())
        assertEquals(1, World.created.last().getRawConfig().customMemoryBackingFiles!!.size)
    }

    @Test
    fun aFinalServiceFieldIsTheOneThatsTapped() {
        World.useSixteen = true
        val vm = manager().openVm()
        vm.run(backing())
        assertEquals(1, World.created.single().getRawConfig().customMemoryBackingFiles!!.size)
    }

    @Test
    fun aFinalServiceFieldGetsItsBinderBackToo() {
        World.useSixteen = true
        val raw = VirtualMachine16(VirtualMachineConfig.Builder(context).setProtectedVm(false).build())
        val before = raw.holder().getBinder()
        GuestRamTap(classes17).run(raw, backing(memoryMb = 0), { raw.run() }, {})
        assertTrue(before === raw.holder().getBinder())
    }
}
