<script setup lang="ts">
import { formatPrice } from '@stuvvion/stuvgraph';

const { block } = defineProps<{ block: { title?: string; products?: string[] } }>();
const ids = (block.products ?? []).join(',');
const { data: products } = await useFetch('/api/products', { query: { ids }, key: `products:${ids}` });
</script>

<template>
    <section v-if="products?.length">
        <h2 v-if="block.title">{{ block.title }}</h2>
        <ul class="products">
            <li v-for="p in products" :key="p.id">
                <img v-if="p.image" :src="p.image.url" :alt="p.image.alt ?? ''" loading="lazy">
                <h3>{{ p.name }}</h3>
                <p><template v-if="p.maxPriceCents > p.priceCents">Desde </template>{{ formatPrice(p.priceCents, p.currency, 'es') }}<template v-if="!p.available"> · Agotado</template></p>
            </li>
        </ul>
    </section>
</template>
