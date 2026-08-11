<script setup lang="ts">
defineOptions({
  name: 'SearchDialog'
});

const loading = ref(false);
const visible = defineModel<boolean>('visible', { default: false });

const { formRef, restoreValidation } = useNaiveForm();

const store = useAuthStore();

async function downloadFile(fileName: string) {
  try {
    window.$message?.loading(`正在获取文件下载链接: ${fileName}`, {
      duration: 0,
      closable: false
    });

    const { error, data } = await request<Api.Document.DownloadResponse>({
      url: 'documents/download',
      params: {
        fileName,
        token: store.token
      },
      baseURL: '/proxy-api'
    });

    window.$message?.destroyAll();

    if (error) {
      window.$message?.error(`文件下载失败: ${error.response?.data?.message || '未知错误'}`);
      return;
    }

    if (data?.downloadUrl) {
      window.open(data.downloadUrl, '_blank');
      window.$message?.success(`文件下载链接已打开: ${fileName}`);
    } else {
      window.$message?.error('未能获取到下载链接');
    }
  } catch (err) {
    window.$message?.destroyAll();
    console.error('文件下载失败:', err);
    window.$message?.error(`文件下载失败: ${fileName}`);
  }
}

const model = ref<Api.KnowledgeBase.SearchParams>(createDefaultModel());

function createDefaultModel(): Api.KnowledgeBase.SearchParams {
  return {
    userId: `${store.userInfo.id}`,
    query: '',
    topK: 10
  };
}

const list = ref<Api.KnowledgeBase.SearchResult[]>([]);

const patterns = ref<string[]>([]);
function highlight(text: string) {
  if (!model.value.query) return false;
  if (text.includes(model.value.query)) return true;
  return false;
}

async function search() {
  loading.value = true;
  const { error, data } = await request<Api.KnowledgeBase.SearchResult[]>({
    url: '/search/hybrid',
    params: model.value,
    baseURL: '/proxy-api'
  });
  if (!error && data) {
    list.value = data || [];
    patterns.value = [model.value.query];
    // 注释掉质量评估调用
    // calculateQuality();
  }
  loading.value = false;
}

function reset() {
  model.value = createDefaultModel();
  patterns.value = [];
  list.value = [];
  // 注释掉质量状态重置
  // quality.value = 'NORMAL';
  restoreValidation();
}

// 注释掉质量相关代码
/*
const quality = ref<'HIGH' | 'MEDIUM' | 'LOW' | 'VERY_LOW' | 'NORMAL'>('NORMAL');

function calculateQuality() {
  if (!list.value || list.value.length === 0) {
    quality.value = 'NORMAL';
    return;
  }
  
  const scores = list.value.map(item => item.score || 0);
  const avgScore = scores.reduce((sum, score) => sum + score, 0) / scores.length;
  const highScoreCount = scores.filter(s => s >= 45).length;
  const lowScoreCount = scores.filter(s => s < 25).length;
  
  if (highScoreCount >= Math.ceil(list.value.length * 0.6) || avgScore >= 45) {
    quality.value = 'HIGH';
  } else if (lowScoreCount >= Math.ceil(list.value.length * 0.6) || avgScore < 25) {
    quality.value = 'VERY_LOW';
  } else if (avgScore >= 35) {
    quality.value = 'MEDIUM';
  } else {
    quality.value = 'LOW';
  }
}

function getQualityStatusProps() {
  switch (quality.value) {
    case 'HIGH':
      return {
        icon: 'icon-ic-round-check-circle',
        title: '搜索结果高度相关',
        message: '搜索结果与您的查询高度匹配（分数≥45），文档内容与您的需求紧密相关。',
        suggestions: ['当前查询词效果很好，可继续深入探索相关主题'],
        status: 'success'
      };
    case 'MEDIUM':
      return {
        icon: 'icon-ic-round-info',
        title: '搜索结果中度相关',
        message: '搜索结果与您的查询基本匹配（分数35-45），大部分文档与您的需求相关。',
        suggestions: ['当前关键词有一定效果，可尝试更精确的表述', '可适当调整搜索范围获取更多结果'],
        status: 'info'
      };
    case 'LOW':
      return {
        icon: 'icon-ic-round-warning',
        title: '搜索结果低度相关',
        message: '搜索结果与您的查询相关性较低（分数25-35），部分文档与您的需求有关。',
        suggestions: ['建议更换更精确的关键词', '检查关键词拼写是否正确', '尝试使用同义词或近义词'],
        status: 'warning'
      };
    case 'VERY_LOW':
      return {
        icon: 'icon-ic-round-error',
        title: '搜索结果几乎不相关',
        message: '搜索结果与您的查询几乎不相关（分数<25），未找到有效匹配内容。',
        suggestions: ['尝试使用更通用的关键词', '检查是否有拼写错误', '考虑使用同义词或扩大搜索范围'],
        status: 'error'
      };
    default:
      return null;
  }
}

function getRelevanceTagProps(score: number) {
  if (score >= 45) {
    return { text: '高相关', type: 'success' as const };
  } else if (score >= 35) {
    return { text: '相关', type: 'info' as const };
  } else if (score >= 25) {
    return { text: '低相关', type: 'warning' as const };
  } else {
    return { text: '不相关', type: 'error' as const };
  }
}
*/

watch(visible, () => {
  if (visible.value) {
    reset();
  }
});
</script>

<template>
  <NModal
    v-model:show="visible"
    preset="dialog"
    title="文献库检索"
    :show-icon="false"
    :mask-closable="false"
    class="w-1000px!"
  >
    <NForm
      ref="formRef"
      :model="model"
      label-placement="left"
      :label-width="60"
      inline
      class="pb-2"
      :show-feedback="false"
    >
      <NGrid>
        <NFormItemGi label="topK" path="topK" class="pr-24px" span="6">
          <NInputNumber
            v-model:value="model.topK"
            placeholder="请输入topK"
            clearable
            :min="1"
            :precision="0"
            :step="10"
          />
        </NFormItemGi>
        <NFormItemGi label="关键字" path="query" class="pr-24px" span="12">
          <NInput v-model:value="model.query" placeholder="请输入关键字" clearable />
        </NFormItemGi>
        <NFormItemGi span="6">
          <NSpace class="w-full" justify="end">
            <NButton @click="reset">
              <template #icon>
                <icon-ic-round-refresh class="text-icon" />
              </template>
              重置
            </NButton>
            <NButton type="primary" ghost @click="search">
              <template #icon>
                <icon-ic-round-search class="text-icon" />
              </template>
              搜索
            </NButton>
          </NSpace>
        </NFormItemGi>
      </NGrid>
    </NForm>
    
    <!-- 注释掉搜索质量提示，使用 v-if="false" 而非 HTML 注释嵌套 -->
    <template v-if="false">
      <div
        v-if="list.length > 0 && getQualityStatusProps()"
        class="mb-4 p-4 rounded-lg"
        :class="{
          'bg-[rgb(var(--success-color)/.1)]': quality === 'HIGH',
          'bg-[rgb(var(--info-color)/.1)]': quality === 'MEDIUM',
          'bg-[rgb(var(--warning-color)/.1)]': quality === 'LOW',
          'bg-[rgb(var(--error-color)/.1)]': quality === 'VERY_LOW'
        }"
      >
        <div class="flex items-start">
          <component
            :is="getQualityStatusProps().icon"
            class="mr-3 mt-0.5"
            :class="{
              'text-[rgb(var(--success-color))]': quality === 'HIGH',
              'text-[rgb(var(--info-color))]': quality === 'MEDIUM',
              'text-[rgb(var(--warning-color))]': quality === 'LOW',
              'text-[rgb(var(--error-color))]': quality === 'VERY_LOW'
            }"
          />
          <div class="flex-1">
            <div class="font-medium mb-1">{{ getQualityStatusProps().title }}</div>
            <div class="text-sm text-gray-600 mb-2">{{ getQualityStatusProps().message }}</div>
            <div v-if="getQualityStatusProps().suggestions.length > 0" class="flex flex-wrap gap-2">
              <span
                v-for="(suggestion, index) in getQualityStatusProps().suggestions"
                :key="index"
                class="text-xs px-2 py-1 rounded bg-white/50"
              >
                {{ suggestion }}
              </span>
            </div>
          </div>
        </div>
      </div>
    </template>
    
    <NSpin :show="loading">
      <NEmpty v-if="list.length === 0" description="暂无数据" class="py-100px" />
      <NScrollbar v-else class="max-h-500px">
        <NCard
          v-for="(item, index) in list"
          :key="index"
          class="my-8"
          embedded
          :segmented="{
            content: true,
            footer: 'soft'
          }"
        >
          <div class="relative">
            <NHighlight
              v-if="highlight(item.textContent)"
              highlight-class="bg-[rgb(var(--primary-400-color))] color-white px-2 mx-1 rd-sm"
              :text="item.textContent"
              :patterns="patterns"
            />
            <span v-else>{{ item.textContent }}</span>
            <div class="absolute right-0 top-0 flex gap-2">
              <!-- 注释掉相关度标签 -->
              <template v-if="false">
                <NTag
                  :bordered="false"
                  :type="getRelevanceTagProps(item.score || 0).type"
                  class="hover:bg-transparent hover:color-transparent"
                >
                  {{ getRelevanceTagProps(item.score || 0).text }}
                </NTag>
              </template>
              <NTag
                :bordered="false"
                class="bg-[rgb(var(--primary-color)/.9)] color-white hover:bg-transparent hover:color-transparent"
              >
                Score: {{ item.score?.toFixed(2) }}
              </NTag>
            </div>
          </div>
          <template #footer>
            <span>来源：{{ item.fileName }}</span>
            <NButton text type="primary" size="small" class="ml-4" @click="downloadFile(item.fileName)">
              <template #icon>
                <icon-mynaui:download class="text-icon" />
              </template>
              下载
            </NButton>
            <!-- 注释掉 relevanceHint -->
            <template v-if="false">
              <span v-if="item.relevanceHint" class="ml-4 text-xs text-gray-500">
                {{ item.relevanceHint }}
              </span>
            </template>
          </template>
        </NCard>
      </NScrollbar>
    </NSpin>
  </NModal>
</template>

<style scoped></style>