<script setup lang="ts">
import { applyVariant, chooseVariant, type Experiment, type Variant } from '@stuvvion/stuvgraph';

/**
 * Cabecera y texto de una entrada. Si tiene una prueba A/B en marcha, el servidor envía el original y la variante se pone al
 * llegar al navegador; hasta entonces no se enseña, para que nadie vea cambiar el texto.
 */
const props = defineProps<{ values: Article; experiment?: Experiment }>();
const variant = shallowRef<Variant | null>(null);
onMounted(() => { if (props.experiment) variant.value = chooseVariant(props.experiment); });
const shown = computed(() => applyVariant(props.values, variant.value));
</script>

<template>
    <div :data-waiting="experiment && !variant ? '' : undefined">
        <h1>{{ shown.title }}</h1>
        <CmsImage :src="shown.image" alt="" priority />
        <RichText :html="shown.content" />
    </div>
</template>
