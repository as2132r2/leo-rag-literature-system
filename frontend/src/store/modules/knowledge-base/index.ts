import { REQUEST_ID_KEY } from '~/packages/axios/src';
import { nanoid } from '~/packages/utils/src';

export const useKnowledgeBaseStore = defineStore(SetupStoreId.KnowledgeBase, () => {
  const tasks = ref<Api.KnowledgeBase.UploadTask[]>([]);
  const activeUploads = ref<Set<string>>(new Set());

  async function loadPendingTasks() {
    const { error, data } = await request<{ tasks: Api.KnowledgeBase.PendingTask[] }>({
      url: '/upload/pending-tasks'
    });

    if (!error && data.tasks) {
      const pendingTasks: Api.KnowledgeBase.UploadTask[] = data.tasks.map(task => ({
        fileMd5: task.fileMd5,
        fileName: task.fileName,
        totalSize: task.totalSize,
        uploadedChunks: task.uploadedChunks,
        totalChunks: task.totalChunks,
        progress: task.progress,
        isPublic: task.isPublic,
        status: UploadStatus.Break,
        file: null,
        chunk: null,
        chunkIndex: 0
      }));

      for (const pendingTask of pendingTasks) {
        if (!tasks.value.find(t => t.fileMd5 === pendingTask.fileMd5)) {
          tasks.value.push(pendingTask);
        }
      }
    }
  }

  async function uploadChunk(task: Api.KnowledgeBase.UploadTask): Promise<boolean> {
    const totalChunks = Math.ceil(task.totalSize / chunkSize);

    const chunkStart = task.chunkIndex * chunkSize;
    const chunkEnd = Math.min(chunkStart + chunkSize, task.totalSize);
    const chunk = task.file.slice(chunkStart, chunkEnd);

    task.chunk = chunk;
    const requestId = nanoid();
    task.requestIds ??= [];
    task.requestIds.push(requestId);
    const { error, data } = await request<Api.KnowledgeBase.Progress>({
      url: '/upload/chunk',
      method: 'POST',
      data: {
        file: task.chunk,
        fileMd5: task.fileMd5,
        chunkIndex: task.chunkIndex,
        totalSize: task.totalSize,
        fileName: task.fileName,
        isPublic: task.isPublic ?? false
      },
      headers: {
        'Content-Type': 'multipart/form-data',
        [REQUEST_ID_KEY]: requestId
      },
      timeout: 10 * 60 * 1000
    });

    task.requestIds = task.requestIds.filter(id => id !== requestId);

    if (error) return false;

    // 更新任务状态
    const updatedTask = tasks.value.find(t => t.fileMd5 === task.fileMd5)!;
    updatedTask.uploadedChunks = data.uploaded;
    updatedTask.progress = Number.parseFloat(data.progress.toFixed(2));

    if (data.uploaded.length === totalChunks) {
      const success = await mergeFile(task);
      if (!success) return false;
    }
    return true;
  }

  async function mergeFile(task: Api.KnowledgeBase.UploadTask) {
    try {
      const { error } = await request({
        url: '/upload/merge',
        method: 'POST',
        data: { fileMd5: task.fileMd5, fileName: task.fileName }
      });
      if (error) return false;

      // 更新任务状态为已完成
      const index = tasks.value.findIndex(t => t.fileMd5 === task.fileMd5);
      tasks.value[index].status = UploadStatus.Completed;
      return true;
    } catch {
      return false;
    }
  }

  /**
   * 异步函数：将上传请求加入队列
   *
   * 本函数处理上传任务的排队和初始化工作它首先检查是否存在相同的文件， 如果不存在，则创建一个新的上传任务，并将其添加到任务队列中最后启动上传流程
   *
   * @param form 包含上传信息的表单，包括文件列表和是否公开的标签
   * @returns 返回一个上传任务对象，无论是已存在的还是新创建的
   */
  async function enqueueUpload(form: Api.KnowledgeBase.Form) {
    try {
      const fileList = form.fileList;
      if (!fileList || fileList.length === 0) {
        window.$message?.error('请选择文件');
        return;
      }

      const fileItem = fileList[0];
      if (!fileItem || !fileItem.file) {
        window.$message?.error('文件信息无效，请重新选择文件');
        return;
      }

      const file = fileItem.file;

      if (file.size === 0) {
        window.$message?.error('文件大小为0，请选择有效文件');
        return;
      }

      window.$message?.info('正在计算文件指纹...');
      const md5 = await calculateMD5(file);

      const existingTask = tasks.value.find(t => t.fileMd5 === md5);
      if (existingTask) {
        if (existingTask.status === UploadStatus.Completed) {
          window.$message?.error('文件已存在');
          return;
        } else if (existingTask.status === UploadStatus.Pending || existingTask.status === UploadStatus.Uploading) {
          window.$message?.error('文件正在上传中');
          return;
        } else if (existingTask.status === UploadStatus.Break) {
          existingTask.status = UploadStatus.Pending;
          startUpload();
          return;
        }
      }

      const newTask: Api.KnowledgeBase.UploadTask = {
        file,
        chunk: null,
        chunkIndex: 0,
        fileMd5: md5,
        fileName: file.name,
        totalSize: file.size,
        isPublic: form.isPublic,
        uploadedChunks: [],
        progress: 0,
        status: UploadStatus.Pending
      };

      tasks.value.push(newTask);
      startUpload();
    } catch (error) {
      console.error('文件上传失败:', error);
      window.$message?.error('文件处理失败，请重新选择文件');
    }
  }

  /** 启动文件上传的异步函数 该函数负责从待上传队列中启动文件上传任务，并管理并发上传的数量 */
  async function startUpload() {
    // 限制可同时上传的文件个数
    if (activeUploads.value.size >= 3) return;
    // 获取待上传的文件
    const pendingTasks = tasks.value.filter(
      t => t.status === UploadStatus.Pending && !activeUploads.value.has(t.fileMd5)
    );

    // 如果没有待上传的文件，则直接返回
    if (pendingTasks.length === 0) return;

    // 获取第一个待上传的文件
    const task = pendingTasks[0];
    task.status = UploadStatus.Uploading;
    activeUploads.value.add(task.fileMd5);

    // 计算文件总片数
    const totalChunks = Math.ceil(task.totalSize / chunkSize);

    try {
      if (task.uploadedChunks.length === totalChunks) {
        const success = await mergeFile(task);
        if (!success) throw new Error('文件合并失败');
      }
      // const promises = [];
      // 遍历所有片数
      for (let i = 0; i < totalChunks; i += 1) {
        // 如果未上传，则上传
        if (!task.uploadedChunks.includes(i)) {
          task.chunkIndex = i;
          // promises.push(uploadChunk(task))
          // eslint-disable-next-line no-await-in-loop
          const success = await uploadChunk(task);
          if (!success) throw new Error('分片上传失败');
        }
      }
      // await Promise.all(promises)
    } catch (e) {
      console.error('%c [ 👉 upload error 👈 ]-168', 'font-size:16px; background:#94cc97; color:#d8ffdb;', e);
      // 如果上传失败，则将任务状态设置为中断
      const index = tasks.value.findIndex(t => t.fileMd5 === task.fileMd5);
      tasks.value[index].status = UploadStatus.Break;
    } finally {
      // 无论成功或失败，都从活跃队列中移除
      activeUploads.value.delete(task.fileMd5);
      // 继续下一个任务
      startUpload();
    }
  }

  return {
    tasks,
    activeUploads,
    enqueueUpload,
    startUpload,
    loadPendingTasks
  };
});
