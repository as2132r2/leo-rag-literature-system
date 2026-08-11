import { useWebSocket } from '@vueuse/core';

export const useChatStore = defineStore(SetupStoreId.Chat, () => {
  const conversationId = ref<string>('');
  const input = ref<Api.Chat.Input>({ message: '' });

  const list = ref<Api.Chat.Message[]>([]);

  const store = useAuthStore();

  const wsUrl = computed(() => {
    if (!store.token) return '';
    return `/proxy-ws/chat/${store.token}`;
  });

  const {
    status: wsStatus,
    data: wsData,
    send: wsSend,
    open: wsOpen,
    close: wsClose
  } = useWebSocket(wsUrl, {
    autoReconnect: {
      retries: 5,
      delay: 1000
    },
    immediate: false
  });

  watch(wsUrl, (newUrl, oldUrl) => {
    if (!newUrl) {
      if (wsStatus.value !== 'CLOSED') {
        wsClose();
      }
      return;
    }
    if (oldUrl && oldUrl !== newUrl) {
      if (wsStatus.value !== 'CLOSED') {
        wsClose();
      }
      setTimeout(() => {
        wsOpen();
      }, 100);
      return;
    }
    if (wsStatus.value === 'CLOSED') {
      wsOpen();
    }
  }, { immediate: true });

  const scrollToBottom = ref<null | (() => void)>(null);

  return {
    input,
    conversationId,
    list,
    wsStatus,
    wsData,
    wsSend,
    wsOpen,
    wsClose,
    scrollToBottom
  };
});
