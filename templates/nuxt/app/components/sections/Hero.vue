<script setup lang="ts">
defineProps<{ block: { headline?: string; body?: string } }>();
</script>

<template>
    <section>
        <h2>{{ block.headline }}</h2>
        <RichText :html="block.body" />
    </section>
</template>
