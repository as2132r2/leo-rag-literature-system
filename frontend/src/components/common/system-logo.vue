<script lang="ts" setup>
import logoImage from '@/assets/svg-icon/logo.png';

defineOptions({ name: 'SystemLogo' });
</script>

<template>
  <img :src="logoImage" alt="Logo" class="h-32px w-32px object-contain" />
</template>

<style scoped></style>
