<script setup lang="ts">
/** HTML que escribe el equipo en Studio. No pases aquí texto que venga de los visitantes. */
defineProps<{ html?: string }>();
</script>

<template>
    <div v-if="html" class="rich-text" v-html="html" />
</template>
