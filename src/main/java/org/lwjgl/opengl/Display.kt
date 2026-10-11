package org.lwjgl.opengl

import org.lwjgl.BufferUtils
import org.lwjgl.glfw.GLFW
import org.lwjgl.glfw.GLFWErrorCallback
import org.lwjgl.glfw.GLFWImage
import org.lwjgl.glfw.GLFWWindowSizeCallback
import org.lwjgl.input.Keyboard
import org.lwjgl.input.Mouse
import org.lwjgl.system.MemoryUtil
import java.nio.Buffer
import java.nio.ByteBuffer
import kotlin.math.sqrt


object Display {
    @JvmStatic
    var title: String = ""
        set(value) {
            field = value
            if (isCreated) {
                GLFW.glfwSetWindowTitle(handle, value)
            }
        }
    @JvmStatic
    var handle: Long = -1
    private var resizable = false

    // When true, creates main window with GLFW_NO_API for Vulkan surface creation.
    // A hidden GL window is created for MC's GL calls that still need a context.
    @JvmStatic
    var vulkanMode = false
    private var dummyGLWindow: Long = 0

    @JvmStatic
    var displayMode: DisplayMode = DisplayMode(640, 480, 24, 60)

    @JvmStatic
    var width = 0

    @JvmStatic
    var height = 0

    @JvmStatic
    var xPos = 0

    @JvmStatic
    var yPos = 0

    @JvmStatic
    val desktopDisplayMode: DisplayMode?
     get() { return availableDisplayModes.maxByOrNull { it.width * it.height } }
    private var window_resized = false
    private var sizeCallback: GLFWWindowSizeCallback? = null

    private var cached_icons: Array<ByteBuffer>? = null
    @JvmStatic
    fun setIcon(icons: Array<ByteBuffer>): Int {
        // LWJGL2 doesn't enforce this to be called after window creation,
        // meaning you have to keep hold the icons to use them when the window is created
        if (!this.cached_icons.contentEquals(icons)) {
            // you have to also clone the byte buffers to avoid seg faults from them being freed
            cached_icons = icons.map { cloneByteBuffer(it) }.toTypedArray()
        }

        if (this.isCreated) {
            GLFW.glfwSetWindowIcon(this.handle, iconsToGLFWBuffer(this.cached_icons!!))
            return 1
        } else {
            return 0
        }
    }


    private fun cloneByteBuffer(original: ByteBuffer): ByteBuffer {
        // code taken from LWJGL2' Display.java
        val clone = BufferUtils.createByteBuffer(original.capacity())
        val old_position = original.position()
        clone.put(original)
        // if compiled with java 11+ calls ByteBuffer.position/ByteBuffer.flip however java <= 8 doesnt have these
        // methods and instead compiles as calls to Buffer.position/Buffer.flip causing crashes on those java versions
        (original as Buffer).position(old_position)
        (clone as Buffer).flip()

        return clone
    }
    private fun iconsToGLFWBuffer(icons: Array<ByteBuffer>): GLFWImage.Buffer {
        val buffer = GLFWImage.create(icons.size)
        icons.forEach { icon ->
            val size: Int = icon.limit() / 4
            val dimension = sqrt(size.toDouble()).toInt()
            GLFWImage.malloc().use { image ->
                buffer.put(image.set(dimension, dimension, icon))
            }
        }
        buffer.flip()
        return buffer
    }

    /** A resize seen by [pollInputLate], handed to the next [update] so that wasResized() still reports it. */
    private var resizedLate = false

    /**
     * Reads the input again in the middle of a frame (VulkanMod's late input sampling): the same as
     * update() but without presenting and without dropping a resize that only this poll saw.
     */
    @JvmStatic
    fun pollInputLate() {
        val before = window_resized
        window_resized = false
        GLFW.glfwPollEvents()
        if (window_resized) resizedLate = true
        window_resized = before || window_resized
        if (Mouse.isCreated()) Mouse.poll()
        if (Keyboard.isCreated()) Keyboard.poll()
    }

    @JvmStatic
    fun update() {
        window_resized = resizedLate
        resizedLate = false
        GLFW.glfwPollEvents()
        if ( Mouse.isCreated() ) {
            Mouse.poll()
//            Mouse.updateCursor();
        }

        if ( Keyboard.isCreated() ) {
            Keyboard.poll()
        }
        // In Vulkan mode, presentation is handled by Vulkan's swap chain.
        // glfwSwapBuffers only works with OpenGL contexts.
        if (!vulkanMode) {
            GLFW.glfwSwapBuffers(handle)
        }
    }

    @JvmStatic
    fun create(pixelFormat: PixelFormat?) {
        // Setup an error callback. The default implementation
        GLFWErrorCallback.createPrint(System.err).set()
        check(GLFW.glfwInit()) { "Unable to initialize GLFW" }
        // Configure GLFW
        GLFW.glfwDefaultWindowHints() // optional, the current window hints are already the default
        GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE) // the window will stay hidden after creation
        GLFW.glfwWindowHint(GLFW.GLFW_RESIZABLE, if (resizable) GLFW.GLFW_TRUE else GLFW.GLFW_FALSE)

        if (vulkanMode) {
            // No OpenGL context on the main window — required for Vulkan surface creation
            GLFW.glfwWindowHint(GLFW.GLFW_CLIENT_API, GLFW.GLFW_NO_API)
        }

        handle =
            GLFW.glfwCreateWindow(displayMode.width, displayMode.height, title, MemoryUtil.NULL, MemoryUtil.NULL)
        width = displayMode.width
        height = displayMode.height

        if (vulkanMode) {
            // Create a hidden 1x1 OpenGL window so MC's GL calls don't crash
            GLFW.glfwDefaultWindowHints()
            GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, GLFW.GLFW_FALSE)
            dummyGLWindow = GLFW.glfwCreateWindow(1, 1, "VulkanMod GL Compat", MemoryUtil.NULL, MemoryUtil.NULL)
            GLFW.glfwMakeContextCurrent(dummyGLWindow)
        } else {
            GLFW.glfwMakeContextCurrent(handle)
        }

        GL.createCapabilities()
        // create general callbacks
        sizeCallback = GLFWWindowSizeCallback.create(Display::resizeCallback)
        GLFW.glfwSetWindowSizeCallback(handle, sizeCallback)
        Mouse.create()
        Keyboard.create()
        GLFW.glfwShowWindow(handle)
        if (this.cached_icons != null) {
            this.setIcon(this.cached_icons!!)
        }
    }

    /**
     * This is a shit code snippet, but at least it works.
     */
    @JvmStatic
    fun setFullscreen(fullscreen: Boolean) {
        println("setFullscreen: $fullscreen")
        runCatching {
            this.resizeCallback(handle, displayMode.width, displayMode.height)
            if (fullscreen) {
                var monitor = GLFW.glfwGetPrimaryMonitor()

                GLFW.glfwSetWindowMonitor(
                    handle,
                    monitor,
                    0,
                    0,
                    width,
                    height,
                    displayMode.frequency
                )
                xPos = displayMode.width / 2
                yPos = displayMode.height / 2
            } else {
                xPos -= width / 2
                yPos -= height / 2
                GLFW.glfwSetWindowMonitor(
                    handle,
                    0L,
                    xPos,// need a xPos
                    yPos,// need a yPos
                    width,
                    height,
                    -1
                )
            }
            GLFW.glfwSetWindowSize(handle, width, height)
        }.onFailure {
            it.printStackTrace()
        }
    }
    @JvmStatic
    val availableDisplayModes: Array<DisplayMode>
        get() {
            val primaryMonitor = GLFW.glfwGetPrimaryMonitor()
            if (primaryMonitor == MemoryUtil.NULL) {
                return arrayOf()
            }
            val videoModes = GLFW.glfwGetVideoModes(primaryMonitor) ?: error("No video modes found")
            return videoModes.map { mode ->
                DisplayMode(
                    mode.width(),
                    mode.height(),
                    mode.redBits() + mode.blueBits() + mode.greenBits(),
                    mode.refreshRate()
                )
            }.toHashSet().toTypedArray()
        }

    private fun resizeCallback(window: Long, width: Int, height: Int) {
        if (window == handle) {
            window_resized = true
            Display.width = width
            Display.height = height
        }
    }

    fun destroyWindow() {
        // free callbacks
        sizeCallback!!.free()
        Mouse.destroy()
        Keyboard.destroy()
        // Destroy the window
        GLFW.glfwDestroyWindow(handle)
        if (vulkanMode && dummyGLWindow != 0L) {
            GLFW.glfwDestroyWindow(dummyGLWindow)
            dummyGLWindow = 0
        }
    }

    @JvmStatic
    fun destroy() {
        destroyWindow()
        // Terminate GLFW and free the error callback
        GLFW.glfwTerminate()
        GLFW.glfwSetErrorCallback(null)?.free()
    }

    @JvmStatic
    val isCreated: Boolean
        get() = handle != -1L

    @JvmStatic
    val isCloseRequested: Boolean
        get() = GLFW.glfwWindowShouldClose(handle)

    @JvmStatic
    val isActive: Boolean
        get() = true

    /**
     * Resizes the window directly.
     *
     * LWJGL2's setDisplayMode is not implemented by this shim, and the compile classpath still
     * carries the real LWJGL2 jar -- so a call to it compiles and then fails at runtime with
     * NoSuchMethodError, because this object is the class that actually gets loaded. This is the
     * supported way to ask for a size, used by the profiling harness to make runs comparable.
     */
    @JvmStatic
    fun setWindowSize(width: Int, height: Int) {
        if (!isCreated) return
        GLFW.glfwSetWindowSize(handle, width, height)
    }

    @JvmStatic
    fun setResizable(isResizable: Boolean) {
        resizable = isResizable
        if (isCreated) {
            GLFW.glfwWindowHint(GLFW.GLFW_RESIZABLE, if (resizable) GLFW.GLFW_TRUE else GLFW.GLFW_FALSE)
        }
    }

    /**
     * The top of the game's own FPS slider, where it is labelled "Unlimited".
     *
     * The game itself agrees this value means no limit -- isFramerateValid() returns false at it,
     * which is what draws the "Unlimited" caption. It still hands the number to Display.sync, so
     * LWJGL2 dutifully holds the frame rate at exactly 260 anyway. That was a hard ceiling on every
     * scene light enough to run faster, and Sync burns the client thread in sleep and yield loops
     * to enforce it, so the cap cost CPU as well as frames.
     */
    private const val UNLIMITED_FPS = 260

    @JvmStatic
    fun sync(fps: Int) {
        if (fps >= UNLIMITED_FPS) return
        Sync.sync(fps)
    }

    @JvmStatic
    fun setVSyncEnabled(enabled: Boolean) {
        if (vulkanMode) {
            // glfwSwapInterval only affects an OpenGL context. In Vulkan the equivalent is the
            // swapchain present mode, so the setting has to be handed to the renderer -- without
            // this the game's vsync option did nothing at all and presentation always ran in
            // whichever mode the swapchain happened to pick.
            net.vulkanmod.vulkan.Vulkan.setVsync(enabled)
        } else {
            GLFW.glfwSwapInterval(if (enabled) 1 else 0)
        }
    }

    @JvmStatic
    fun wasResized(): Boolean = window_resized
}