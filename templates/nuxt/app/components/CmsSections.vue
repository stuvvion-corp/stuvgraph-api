<script setup lang="ts">
import type { Component } from 'vue';
import Hero from './sections/Hero.vue';
import Products from './sections/Products.vue';

/**
 * Un componente por cada grupo de campos del proyecto, con su identificador como clave (Studio › Field Groups). Para ver los campos
 * de cada uno: GET /v2/schema?format=typescript.
 */
const SECTIONS: Record<string, Component> = { heroSection: Hero, productsSection: Products };
defineProps<{ blocks?: Block[] }>();
const dev = import.meta.dev;
</script>

<template>
    <template v-for="(block, i) in blocks" :key="i">
        <component :is="SECTIONS[block.__component]" v-if="SECTIONS[block.__component]" :block="block" />
        <p v-else-if="dev" class="notice">Falta el componente «{{ block.__component }}» en components/CmsSections.vue.</p>
    </template>
</template>
