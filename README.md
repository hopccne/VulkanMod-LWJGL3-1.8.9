# VulkanMod LWJGL3 1.8.9

A complete modernization of Minecraft 1.8.9's rendering pipeline.

## What This Does

**Three layers of engineering:**

1. **LWJGL2 → LWJGL3 Migration**: Minecraft 1.8.9 was built on LWJGL2 (2009). 
   This project completely refactors the rendering system to use LWJGL3's 
   modern Java Native Interface bindings.

2. **OpenGL → Vulkan**: Replaces the aging OpenGL 2.1 pipeline with Vulkan's 
   modern, explicit graphics API for lower CPU overhead and better driver 
   compatibility.

3. **Full 1.8.9 Compatibility**: Maintains complete compatibility with 1.8.9 
   mods, servers, and gameplay.

## Comparison

| Lunar Client | VulkanMod |
| :---: | :---: |
| ![Lunar Client](lunar.png) | ![VulkanMod](vulkanmod.png) |

## Why This Matters

- **Performance**: Vulkan reduces draw call overhead significantly
- **Compatibility**: Modern graphics APIs on legacy Minecraft
- **Foundation**: Enables other modern features on 1.8.9
- **Hardware**: Runs on Intel iGPU, old GPUs, ARM (theoretically)
