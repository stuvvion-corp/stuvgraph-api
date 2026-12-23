<script setup lang="ts">
import { imageSrcSet, imageUrl, type ImageRatio } from '@stuvvion/stuvgraph';

/** Imagen de la biblioteca en el tamaño que necesita cada pantalla. */
const { ratio = '16:9', sizes = '(min-width: 768px) 720px, 100vw' } = defineProps<{ src?: string; alt: string; ratio?: ImageRatio; sizes?: string; priority?: boolean }>();
</script>

<template>
    <img
        v-if="src" :src="imageUrl(src, { width: 828, ratio })" :srcset="imageSrcSet(src, { ratio })" :sizes="sizes" :alt="alt"
        :style="{ aspectRatio: ratio.replace(':', ' / ') }" :loading="priority ? 'eager' : 'lazy'" :fetchpriority="priority ? 'high' : undefined"
    >
</template>
