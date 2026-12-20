import {
    Alert, Button, Card, DatePicker, Form, Input, InputNumber, message, Modal, Popconfirm,
    Radio, Select, Space, Table, Tooltip, Upload, Switch, Tag, Badge, Divider, Typography,
} from "antd";
import {DownloadOutlined, PlusOutlined, RedoOutlined, UploadOutlined} from "@ant-design/icons";
import React, {useEffect, useRef, useState} from "react";
import {doDeleteRequest, doGetRequest, doPostRequest, doUploadRequestWithParams} from "@/util/http";
import {request} from "@@/exports";
import {TASK_API, TASK_TYPE} from "@/services/task";
import {SETTING_API} from "@/services/shoes";
import moment from "moment";
import TaskItemModal from "../components/TaskItemModal";
import {
    STOCKX_ORDER_TYPE_OPTIONS,
    STOCKX_SHIPMENT_TYPE_OPTIONS,
    STOCKX_PURCHASE_OPERATION_OPTIONS,
    STOCKX_TASK_OPTIONS,
    EBAY_TASK_OPTIONS,
    ALL_TASK_OPTIONS,
    TASK_TYPE_LABELS,
} from "./taskOptions";
import TaskOperationCounts from "./TaskOperationCounts";
import {formatRatePercent} from "./taskParamFormat";
import {
    isRememberedEbayRepriceTask,
    parseEbayRepriceTaskParams,
    readEbayRepricePreset,
    saveEbayRepricePreset,
    shouldApplyServerEbayRepricePreset,
} from "./ebayRepricePreset";
import ExcelFieldHint, {ExcelFieldHintProps} from "@/components/ExcelFieldHint";

interface TaskRecord {
    id: string;
    platform: string;
    taskType: string;
    accountName: string;
    params: string;
    startTime: string;
    endTime: string;
    cost: string;
    status: string;
    failReason: string;
    round: number;
    attributes: string;
    priceDownCount: number;
    listingCount: number;
    delistCount: number;
    pendingOperationCount: number;
    rerunnable: boolean;
}

interface StockXRateStatus {
    accountName: string;
    mode: 'BULK_ACTIVE' | 'SINGLE_FALLBACK' | 'BULK_RECOVERING' | 'GLOBAL_COOLDOWN' | 'BLOCKED_COOLDOWN';
    nextBatchProbeAt: number;
    nextGlobalProbeAt: number;
    currentBulkBatchSize: number;
    bulkRequestCount: number;
    bulkItemCount: number;
    singleRequestCount: number;
    singleItemCount: number;
    batchRateLimitCount: number;
    generalRateLimitCount: number;
    noResponseCount: number;
    bulkBatchRateLimitCount?: number;
    singleBatchRateLimitCount?: number;
    bulkGeneralRateLimitCount?: number;
    singleGeneralRateLimitCount?: number;
    unclassifiedBatchRateLimitCount?: number;
    unclassifiedGeneralRateLimitCount?: number;
    networkNoResponseCount?: number;
    http403Count?: number;
    blockScriptCount?: number;
    bulkNetworkNoResponseCount?: number;
    singleNetworkNoResponseCount?: number;
    bulkHttp403Count?: number;
    singleHttp403Count?: number;
    bulkBlockScriptCount?: number;
    singleBlockScriptCount?: number;
    unclassifiedNoResponseCount?: number;
    globalCooldownCount?: number;
    blockedCooldownCount?: number;
    probeAttemptCount: number;
    probeSuccessCount: number;
    confirmedPriceUpdateCount: number;
    lastSignal?: string;
    lastRateLimitAt: number;
}

const formatTaskReason = (record: TaskRecord) => {
    if (!record.failReason || record.taskType !== 'fetch_orders') return record.failReason;
    return record.failReason
        .replace(/^(已完成|已取消|待处理|待付款)第(\d+)页查询失败$/,
            '$1订单第$2页查询失败（历史任务，未自动重试）')
        .replace(/^(已完成|已取消|待处理|待付款)响应缺少edges字段$/,
            '$1订单查询失败（StockX响应缺少订单数据）');
};

const SORT_OPTIONS = [
    {label: '精选', value: 'featured'},
    {label: 'Top Selling', value: 'most-active'},
    {label: 'Price: Low to High', value: 'lowest_ask'},
    {label: '出价: 从高到低', value: 'highest_bid'},
    {label: 'Recent Price Drops', value: 'recent_asks'},
    {label: 'Total Sold: High to Low', value: 'deadstock_sold'},
    {label: '发布日期', value: 'release_date'},
    {label: 'Last Sale: High to Low', value: 'last_sale'},
];

const CREATE_FORM_LABEL_WIDTH = 120;

const BidFeeMonitorFields = ({includeOutsideExcel = false}: {includeOutsideExcel?: boolean}) => <>
    <Form.Item name="bidFeeMonitorEnabled" label="费率监控" valuePropName="checked" initialValue={false}
               extra="开启后会按当前现货标价扣除手续费，拦截不盈利的求购价。">
        <Switch checkedChildren="开启" unCheckedChildren="关闭"/>
    </Form.Item>
    <Form.Item noStyle shouldUpdate={(prev, cur) =>
        prev.bidFeeMonitorEnabled !== cur.bidFeeMonitorEnabled}>
        {({getFieldValue}) => getFieldValue('bidFeeMonitorEnabled') ? <>
            <Form.Item name="bidMerchantFeeRate" label="手续费比例" initialValue={0.07}
                       rules={[{required: true, message: '请输入手续费比例'}]}
                       extra="0.07 表示 7%">
                <InputNumber min={0} max={1} step={0.01} precision={2} style={{width: 220}}/>
            </Form.Item>
            <Form.Item name="bidMinMerchantFee" label="最低手续费($)" initialValue={5.79}
                       rules={[{required: true, message: '请输入最低手续费'}]}>
                <InputNumber min={0} step={0.01} precision={2} style={{width: 220}}/>
            </Form.Item>
            <Form.Item name="bidTransferFeeRate" label="转账费比例" initialValue={0.03}
                       rules={[{required: true, message: '请输入转账费比例'}]}
                       extra="0.03 表示 3%">
                <InputNumber min={0} max={1} step={0.01} precision={2} style={{width: 220}}/>
            </Form.Item>
            {includeOutsideExcel && (
                <Form.Item name="processOutsideExcel" label="处理Excel外商品"
                           valuePropName="checked" initialValue={false}
                           extra="开启后，Excel 外的有效出价也会追价；不受最高价限制，但不盈利时会压到 $1。">
                    <Switch checkedChildren="处理" unCheckedChildren="忽略"/>
                </Form.Item>
            )}
        </> : null}
    </Form.Item>
</>;

const EBAY_MANAGE_UPLOADS: Record<string, {
    name: string; api: string; template: string; requiredFields: string[]; optionalFields?: string[]; note: string;
}> = {
    ebay_end_listings: {
        name: '按编号下架', api: TASK_API.EBAY_START_END_LISTINGS, template: TASK_API.EBAY_END_LISTINGS_TEMPLATE,
        requiredFields: ['物品编号'],
        note: '只读第一列，填物品编号或商品链接都行；可直接上传「获取刊登」导出的表。',
    },
    ebay_relist_listings: {
        name: '按编号重新上架', api: TASK_API.EBAY_START_RELIST_LISTINGS,
        template: TASK_API.EBAY_RELIST_LISTINGS_TEMPLATE,
        requiredFields: ['物品编号'],
        note: '填已结束刊登的物品编号；重新上架后eBay会生成新编号，任务明细里可以看到。仍在售或已重新上架过的会跳过。',
    },
    ebay_set_price: {
        name: '指定尺码改价', api: TASK_API.EBAY_START_SET_PRICE, template: TASK_API.EBAY_SET_PRICE_TEMPLATE,
        requiredFields: ['物品编号', '尺码', '新价格(USD)'], optionalFields: ['SKU'],
        note: '尺码填eBay页面上显示的尺码（如9.5）；新价格为空的行忽略。可直接上传「获取刊登」导出的表，在「新价格」列填上价格即可。',
    },
    ebay_set_quantity: {
        name: '指定尺码改库存', api: TASK_API.EBAY_START_SET_QUANTITY, template: TASK_API.EBAY_SET_QUANTITY_TEMPLATE,
        requiredFields: ['物品编号', '尺码', '新库存'], optionalFields: ['SKU'],
        note: '新库存填0到100的整数（改完后的可售数量），为空的行忽略；尺码填eBay页面上显示的尺码（如9.5）。单尺码刊登改成0时，店铺没开缺货控制的话eBay会直接结束该刊登。',
    },
};

const TaskPage = () => {
    const [conditionForm] = Form.useForm();
    const [taskList, setTaskList] = useState<TaskRecord[]>([]);
    const [pageIndex, setPageIndex] = useState(1);
    const [pageSize, setPageSize] = useState(10);
    const [total, setTotal] = useState(0);
    const [stockxRateStatus, setStockxRateStatus] = useState<StockXRateStatus[]>([]);
    const taskListRequestingRef = useRef(false);

    const [taskItemModalVisible, setTaskItemModalVisible] = useState(false);
    const [selectedTaskId, setSelectedTaskId] = useState<string | null>(null);
    const [selectedTaskRecord, setSelectedTaskRecord] = useState<TaskRecord | null>(null);

    const [paramsModalVisible, setParamsModalVisible] = useState(false);
    const [paramsModalData, setParamsModalData] = useState<Record<string, any> | null>(null);

    const [previewVisible, setPreviewVisible] = useState(false);
    const [previewData, setPreviewData] = useState<any[]>([]);
    const [previewTitle, setPreviewTitle] = useState('');
    const [previewColumns, setPreviewColumns] = useState<any[]>([]);

    // 新建任务
    const [createModalVisible, setCreateModalVisible] = useState(false);
    const [createForm] = Form.useForm();
    const [createPlatform, setCreatePlatform] = useState<string>('stockx');
    const [createTaskType, setCreateTaskType] = useState<string>('price_down');
    const [stockxAccounts, setStockxAccounts] = useState<any[]>([]);
    const [creating, setCreating] = useState(false);
    const createFormDirtyRef = useRef(false);
    const presetRequestRef = useRef(0);
    const latestServerTaskIdRef = useRef<Record<string, string>>({});

    useEffect(() => { queryTaskList(); }, [pageIndex, pageSize]);

    useEffect(() => {
        const requestId = ++presetRequestRef.current;
        createFormDirtyRef.current = false;
        if (!createModalVisible || createPlatform !== 'ebay' || !isRememberedEbayRepriceTask(createTaskType)) {
            return;
        }
        const taskType = createTaskType;
        const localPreset = readEbayRepricePreset(taskType);
        if (localPreset) {
            createForm.setFieldsValue(localPreset.values);
        }
        request(TASK_API.PAGE, {
            method: 'GET',
            params: {platform: 'ebay', taskType, pageIndex: 1, pageSize: 1},
            skipErrorHandler: true,
        }).then((res: any) => {
            if (presetRequestRef.current !== requestId) return;
            const latest = res?.success ? res.data?.[0] : null;
            if (!latest?.id) return;
            const latestId = String(latest.id);
            latestServerTaskIdRef.current[taskType] = latestId;
            if (!shouldApplyServerEbayRepricePreset(localPreset, latestId)) return;
            const parsed = parseEbayRepriceTaskParams(taskType, latest.params);
            if (!parsed) return;
            saveEbayRepricePreset(taskType, parsed, {taskId: latestId, lastKnownServerTaskId: latestId});
            if (!createFormDirtyRef.current) {
                createForm.setFieldsValue(parsed);
            }
        }).catch(() => {});
        return () => {
            presetRequestRef.current += 1;
        };
    }, [createModalVisible, createPlatform, createTaskType]);

    useEffect(() => {
        const shouldPoll = taskList.some(t =>
            t.status === 'running' || t.status === '运行中' || (t.pendingOperationCount || 0) > 0
        ) || stockxRateStatus.some(s => s.mode !== 'BULK_ACTIVE');
        if (!shouldPoll) return;
        // 每次刷新都会聚合任务明细统计，15s 足够观察进度；页面在后台时不轮询
        const timer = setInterval(() => {
            if (document.visibilityState === 'visible') queryTaskList();
        }, 15000);
        return () => clearInterval(timer);
    }, [taskList, stockxRateStatus]);

    const queryTaskList = () => {
        if (taskListRequestingRef.current) return;
        taskListRequestingRef.current = true;
        let startTime = conditionForm.getFieldValue("startTime");
        if (startTime) startTime = moment(startTime).format('YYYY-MM-DD HH:mm:ss');
        let endTime = conditionForm.getFieldValue("endTime");
        if (endTime) endTime = moment(endTime).format('YYYY-MM-DD HH:mm:ss');
        const taskType = conditionForm.getFieldValue("taskType");
        const platform = conditionForm.getFieldValue("platform");
        const status = conditionForm.getFieldValue("status");
        doGetRequest(TASK_API.PAGE, {taskType, platform, startTime, endTime, status, pageIndex, pageSize}, {
            onSuccess: res => {
                const data = res.data || [];
                setTaskList(data);
                setTotal(res.total || 0);
                if (selectedTaskId) {
                    const updated = data.find((t: TaskRecord) => t.id === selectedTaskId);
                    if (updated) setSelectedTaskRecord(updated);
                }
            },
            onFinally: () => { taskListRequestingRef.current = false; },
        });
        doGetRequest(TASK_API.STOCKX_RATE_STATUS, {}, {
            onSuccess: res => setStockxRateStatus(res.data || []),
        });
    }

    const rateMode = (mode: StockXRateStatus['mode']) => {
        const values = {
            BULK_ACTIVE: {label: 'Bulk正常', color: 'green'},
            SINGLE_FALLBACK: {label: 'Single降级', color: 'orange'},
            BULK_RECOVERING: {label: 'Bulk恢复中', color: 'blue'},
            GLOBAL_COOLDOWN: {label: '双通道冷却', color: 'red'},
            BLOCKED_COOLDOWN: {label: '403/Block拦截冷却', color: 'volcano'},
        } as const;
        return values[mode] || {label: mode, color: 'default'};
    };

    const nextProbeText = (record: StockXRateStatus) => {
        const timestamp = record.mode === 'GLOBAL_COOLDOWN' || record.mode === 'BLOCKED_COOLDOWN'
            ? record.nextGlobalProbeAt : record.nextBatchProbeAt;
        return timestamp > 0 ? moment(timestamp).format('MM-DD HH:mm:ss') : '-';
    };

    const rateColumns = [
        {title: '账号', dataIndex: 'accountName', width: 130},
        {title: '通道', dataIndex: 'mode', width: 120, render: (mode: StockXRateStatus['mode']) => {
            const value = rateMode(mode);
            return <Tag color={value.color}>{value.label}</Tag>;
        }},
        {title: '下次真实探测', width: 145, render: (_: any, record: StockXRateStatus) => nextProbeText(record)},
        {title: 'Bulk请求 / 商品', width: 135, render: (_: any, r: StockXRateStatus) => `${r.bulkRequestCount} / ${r.bulkItemCount}`},
        {title: 'Single请求 / 商品', width: 140, render: (_: any, r: StockXRateStatus) => `${r.singleRequestCount} / ${r.singleItemCount}`},
        {title: 'Bulk限流 配额 / 通用', width: 155, render: (_: any, r: StockXRateStatus) =>
                `${r.bulkBatchRateLimitCount ?? 0} / ${r.bulkGeneralRateLimitCount ?? 0}`},
        {title: 'Single限流 配额 / 通用', width: 165, render: (_: any, r: StockXRateStatus) =>
                `${r.singleBatchRateLimitCount ?? 0} / ${r.singleGeneralRateLimitCount ?? 0}`},
        {title: 'Bulk异常 网络 / 403 / Block', width: 185, render: (_: any, r: StockXRateStatus) =>
                `${r.bulkNetworkNoResponseCount ?? 0} / ${r.bulkHttp403Count ?? 0} / ${r.bulkBlockScriptCount ?? 0}`},
        {title: 'Single异常 网络 / 403 / Block', width: 195, render: (_: any, r: StockXRateStatus) =>
                `${r.singleNetworkNoResponseCount ?? 0} / ${r.singleHttp403Count ?? 0} / ${r.singleBlockScriptCount ?? 0}`},
        {title: '历史未细分429 批量 / 通用', width: 190, render: (_: any, r: StockXRateStatus) =>
                `${r.unclassifiedBatchRateLimitCount ?? r.batchRateLimitCount ?? 0} / ${r.unclassifiedGeneralRateLimitCount ?? r.generalRateLimitCount ?? 0}`},
        {title: '历史未细分异常', width: 125, render: (_: any, r: StockXRateStatus) =>
                r.unclassifiedNoResponseCount ?? r.noResponseCount ?? 0},
        {title: '完全限流 / 拦截冷却', width: 155, render: (_: any, r: StockXRateStatus) =>
                `${r.globalCooldownCount ?? 0} / ${r.blockedCooldownCount ?? 0}`},
        {title: '探测成功 / 次数', width: 125, render: (_: any, r: StockXRateStatus) => `${r.probeSuccessCount} / ${r.probeAttemptCount}`},
        {title: '已确认压价', dataIndex: 'confirmedPriceUpdateCount', width: 100},
        {title: '最近信号', dataIndex: 'lastSignal', width: 125, render: (v: string) => v || '-'},
    ];

    const handleCancelTask = (record: TaskRecord) => {
        doPostRequest(`${TASK_API.CANCEL_BY_ID}?taskId=${record.id}`, {}, {
            onSuccess: () => { message.success('已发送取消信号'); setTimeout(queryTaskList, 2000); }
        });
    }

    const handleDeleteTask = (record: TaskRecord) => {
        doDeleteRequest(TASK_API.DELETE, {taskId: record.id}, {
            onSuccess: () => { message.success("删除成功"); queryTaskList(); }
        });
    }

    const handleResumeTask = (record: TaskRecord) => {
        doPostRequest(`${TASK_API.LIFECYCLE}/${record.id}/resume`, {}, {
            onSuccess: () => {
                message.success('任务已继续执行');
                queryTaskList();
            },
            onError: res => message.error(res.errorMsg || '任务继续执行失败'),
        });
    }

    const handleRerunTask = (record: TaskRecord) => {
        doPostRequest(`${TASK_API.LIFECYCLE}/${record.id}/rerun`, {}, {
            onSuccess: res => {
                message.success(`已创建重跑任务${res.data ? ` #${res.data}` : ''}`);
                queryTaskList();
            },
            onError: res => message.error(res.errorMsg || '任务重跑失败'),
        });
    }

    // ==================== 新建任务 ====================

    const openCreateModal = () => {
        createForm.resetFields();
        setCreatePlatform('stockx');
        setCreateTaskType('price_down');
        setCreateModalVisible(true);
        if (stockxAccounts.length === 0) {
            doGetRequest(SETTING_API.STOCKX_ACCOUNTS, {}, {
                onSuccess: res => setStockxAccounts((res.data || []).filter((a: any) => a.enabled))
            });
        }
    }

    const handleCreateTask = () => {
        createForm.validateFields().then((values: any) => {
            setCreating(true);
            if (createPlatform === 'ebay' && createTaskType === 'ebay_bulk_listing') {
                const file = values.ebayListingExcel?.[0]?.originFileObj;
                if (!file) { message.error('请上传eBay批量上架Excel'); setCreating(false); return; }
                const region = values.ebayRegion || 'hk';
                doUploadRequestWithParams(TASK_API.EBAY_START_BULK_LISTING, file, {region}, {
                    onSuccess: (res: any) => {
                        if (!res.success) {
                            message.error(res.errorMsg || 'eBay批量上架任务创建失败');
                            setCreating(false);
                            return;
                        }
                        message.success(`eBay${region === 'us' ? '美区' : '港区'}批量上架任务已创建${res.data ? ` #${res.data}` : ''}`);
                        setCreateModalVisible(false);
                        queryTaskList();
                        setCreating(false);
                    },
                    onError: () => { message.error('eBay批量上架Excel上传失败'); setCreating(false); },
                });
            } else if (createPlatform === 'ebay' && createTaskType === 'ebay_poison_listing') {
                const file = values.ebayPoisonListingExcel?.[0]?.originFileObj;
                if (!file) { message.error('请上传货号Excel'); setCreating(false); return; }
                const region = values.ebayRegion || 'hk';
                doUploadRequestWithParams(TASK_API.EBAY_START_POISON_LISTING, file, {region}, {
                    onSuccess: (res: any) => {
                        if (!res.success) {
                            message.error(res.errorMsg || 'eBay得物价上架任务创建失败');
                            setCreating(false);
                            return;
                        }
                        message.success(`eBay${region === 'us' ? '美区' : '港区'}得物价上架任务已创建${res.data ? ` #${res.data}` : ''}`);
                        setCreateModalVisible(false);
                        queryTaskList();
                        setCreating(false);
                    },
                    onError: () => { message.error('货号Excel上传失败'); setCreating(false); },
                });
            } else if (createPlatform === 'ebay' && EBAY_MANAGE_UPLOADS[createTaskType]) {
                const config = EBAY_MANAGE_UPLOADS[createTaskType];
                const file = values.ebayManageExcel?.[0]?.originFileObj;
                if (!file) { message.error('请上传物品编号Excel'); setCreating(false); return; }
                doUploadRequestWithParams(config.api, file, {}, {
                    onSuccess: (res: any) => {
                        if (!res.success) {
                            message.error(res.errorMsg || `${config.name}任务创建失败`);
                            setCreating(false);
                            return;
                        }
                        message.success(`${config.name}任务已创建${res.data ? ` #${res.data}` : ''}`);
                        setCreateModalVisible(false);
                        queryTaskList();
                        setCreating(false);
                    },
                    onError: () => { message.error('Excel上传失败'); setCreating(false); },
                });
            } else if (createPlatform === 'ebay' && createTaskType === 'ebay_fetch_listings') {
                doPostRequest(TASK_API.EBAY_START_FETCH_LISTINGS, {
                    scope: values.ebayListingScope || 'active',
                    viewDays: values.ebayViewDays ?? 30,
                }, {
                    onSuccess: (res: any) => {
                        if (!res.success) {
                            message.error(res.errorMsg || '获取刊登任务创建失败');
                            return;
                        }
                        message.success(`获取刊登任务已创建${res.data ? ` #${res.data}` : ''}`);
                        setCreateModalVisible(false);
                        queryTaskList();
                    },
                    onError: (res: any) => message.error(res.errorMsg || '获取刊登任务创建失败'),
                    onFinally: () => setCreating(false),
                });
            } else if (createPlatform === 'ebay' && createTaskType === 'ebay_rebind_decoupled') {
                doPostRequest(TASK_API.EBAY_START_REBIND_DECOUPLED, {
                    maxCount: values.ebayRebindMaxCount ?? 0,
                    dryRun: Boolean(values.ebayRebindDryRun),
                }, {
                    onSuccess: (res: any) => {
                        if (!res.success) {
                            message.error(res.errorMsg || '修复脱钩刊登任务创建失败');
                            return;
                        }
                        message.success(`修复脱钩刊登任务已创建${res.data ? ` #${res.data}` : ''}`);
                        setCreateModalVisible(false);
                        queryTaskList();
                    },
                    onError: (res: any) => message.error(res.errorMsg || '修复脱钩刊登任务创建失败'),
                    onFinally: () => setCreating(false),
                });
            } else if (createPlatform === 'ebay' && createTaskType === 'ebay_add_tracking') {
                const file = values.ebayTrackingExcel?.[0]?.originFileObj;
                if (!file) { message.error('请上传追踪号码Excel'); setCreating(false); return; }
                doUploadRequestWithParams(TASK_API.EBAY_START_ADD_TRACKING, file, {}, {
                    onSuccess: (res: any) => {
                        if (!res.success) {
                            message.error(res.errorMsg || 'eBay添加追踪号码任务创建失败');
                            setCreating(false);
                            return;
                        }
                        message.success(`eBay添加追踪号码任务已创建${res.data ? ` #${res.data}` : ''}`);
                        setCreateModalVisible(false);
                        queryTaskList();
                        setCreating(false);
                    },
                    onError: () => { message.error('追踪号码Excel上传失败'); setCreating(false); },
                });
            } else if (createPlatform === 'ebay' && createTaskType === 'ebay_profit_price') {
                // Excel 选填，所以自己组 FormData（doUploadRequestWithParams 要求必须有文件）。
                const taskName = 'eBay盈利改价';
                const formData = new FormData();
                formData.append('intervalHours', String(values.profitIntervalHours));
                formData.append('agFreights', values.agFreights.join(','));
                formData.append('nonAgFreights', values.nonAgFreights.join(','));
                formData.append('profitThreshold', String(values.profitThreshold));
                formData.append('profitLow', String(values.profitLow));
                formData.append('profitHigh', String(values.profitHigh));
                if (values.adRateAdjustEnabled) formData.append('adRateAdjust', String(values.adRateAdjust));
                if (values.leadEnabled) {
                    formData.append('leadMinSkuCount', String(values.leadMinSkuCount));
                    formData.append('leadProfit', String(values.leadProfit));
                }
                if (values.promoEnabled) {
                    formData.append('discountPercent', String(values.promoDiscountPercent));
                    formData.append('sellerSharePercent', String(values.promoSellerSharePercent));
                }
                const file = values.ebayProfitExcel?.[0]?.originFileObj;
                if (file) formData.append('file', file);
                const submittedTaskType = createTaskType;
                saveEbayRepricePreset(submittedTaskType, values, {
                    lastKnownServerTaskId: latestServerTaskIdRef.current[submittedTaskType],
                });
                request(TASK_API.EBAY_START_PROFIT_PRICE, {method: 'POST', data: formData})
                    .then((res: any) => {
                        if (!res.success) {
                            message.error(res.errorMsg || `${taskName}任务创建失败`);
                            return;
                        }
                        const createdId = res.data ? String(res.data) : null;
                        if (createdId) latestServerTaskIdRef.current[submittedTaskType] = createdId;
                        saveEbayRepricePreset(submittedTaskType, values, {
                            taskId: createdId,
                            lastKnownServerTaskId: createdId || latestServerTaskIdRef.current[submittedTaskType],
                        });
                        message.success(`${taskName}任务已创建${res.data ? ` #${res.data}` : ''}`);
                        setCreateModalVisible(false);
                        queryTaskList();
                    })
                    .catch(() => message.error(`${taskName}任务创建失败`))
                    .finally(() => setCreating(false));
            } else if (createPlatform === 'ebay' && createTaskType === 'ebay_price_sync') {
                saveEbayRepricePreset('ebay_price_sync', values, {
                    lastKnownServerTaskId: latestServerTaskIdRef.current.ebay_price_sync,
                });
                doPostRequest(TASK_API.EBAY_START_PRICE_SYNC, {
                    intervalHours: values.intervalHours,
                    priceMultiplier: values.priceMultiplier,
                    priceAddition: values.priceAddition,
                }, {
                    onSuccess: (res: any) => {
                        if (!res.success) {
                            message.error(res.errorMsg || 'eBay定时改价任务创建失败');
                            return;
                        }
                        const createdId = res.data ? String(res.data) : null;
                        if (createdId) latestServerTaskIdRef.current.ebay_price_sync = createdId;
                        saveEbayRepricePreset('ebay_price_sync', values, {
                            taskId: createdId,
                            lastKnownServerTaskId: createdId || latestServerTaskIdRef.current.ebay_price_sync,
                        });
                        message.success(`eBay定时改价任务已创建${res.data ? ` #${res.data}` : ''}`);
                        setCreateModalVisible(false);
                        queryTaskList();
                    },
                    onFinally: () => setCreating(false),
                });
            } else if (createPlatform === 'ebay' && createTaskType === 'ebay_delist') {
                doPostRequest(TASK_API.EBAY_START_DELIST, {styleIds: []}, {
                    onSuccess: (res: any) => {
                        message.success(`eBay下架任务已创建${res.data ? ` #${res.data}` : ''}`);
                        setCreateModalVisible(false);
                        queryTaskList();
                    },
                    onError: (res: any) => message.error(res.errorMsg || 'eBay下架任务创建失败'),
                    onFinally: () => setCreating(false),
                });
            } else if (createPlatform === 'ebay' && createTaskType === 'ebay_zero_stock') {
                doPostRequest(TASK_API.EBAY_START_ZERO_STOCK, {styleIds: []}, {
                    onSuccess: (res: any) => {
                        message.success(`eBay库存清零任务已创建${res.data ? ` #${res.data}` : ''}`);
                        setCreateModalVisible(false);
                        queryTaskList();
                    },
                    onError: (res: any) => message.error(res.errorMsg || 'eBay库存清零任务创建失败'),
                    onFinally: () => setCreating(false),
                });
            } else if (createPlatform === 'ebay' && createTaskType === 'ebay_fetch_orders') {
                doPostRequest(TASK_API.EBAY_START_FETCH_ORDERS, {days: values.ebayOrderDays ?? 90}, {
                    onSuccess: (res: any) => {
                        if (!res.success) {
                            message.error(res.errorMsg || 'eBay获取订单任务创建失败');
                            return;
                        }
                        message.success(`eBay获取订单任务已创建${res.data ? ` #${res.data}` : ''}`);
                        setCreateModalVisible(false);
                        queryTaskList();
                    },
                    onError: (res: any) => message.error(res.errorMsg || 'eBay获取订单任务创建失败'),
                    onFinally: () => setCreating(false),
                });
            } else if (createPlatform === 'stockx' && createTaskType === 'listing') {
                const modelNoSearch = values.searchMode === 'model_no';
                if (modelNoSearch) {
                    const modelNoFile = values.searchModelNoExcel?.[0]?.originFileObj;
                    if (!modelNoFile) { message.error('请上传货号Excel'); setCreating(false); return; }
                    doUploadRequestWithParams(TASK_API.START_MODEL_NO_SEARCH_LIST_BY_EXCEL, modelNoFile, {
                        accountId: values.accountId,
                        searchType: values.searchType || 'shoes',
                        maxListCount: String(values.maxListCount || 0),
                    }, {
                        onSuccess: () => { message.success('任务已创建'); setCreateModalVisible(false); queryTaskList(); setCreating(false); },
                        onError: () => { message.error('任务创建失败'); setCreating(false); },
                    });
                    return;
                }
                doPostRequest(TASK_API.START_SEARCH_LIST, {
                    accountId: values.accountId,
                    searchMode: 'keyword',
                    keywords: values.keywords,
                    sorts: (values.sorts || ['featured']).join(','),
                    pageCount: values.pageCount || 3,
                    searchType: values.searchType || 'shoes',
                    maxListCount: values.maxListCount || 0,
                }, {
                    onSuccess: () => { message.success('任务已创建'); setCreateModalVisible(false); queryTaskList(); },
                    onFinally: () => setCreating(false),
                });
            } else if (createPlatform === 'stockx' && createTaskType === 'model_search') {
                const file = values.modelNoExcel?.[0]?.originFileObj;
                if (!file) { message.error('请上传Excel'); setCreating(false); return; }
                doUploadRequestWithParams(TASK_API.START_MODEL_NO_SEARCH_LIST, file, {
                    accountId: values.accountId,
                    operation: values.modelSearchOperation || 'fetch_price',
                }, {
                    onSuccess: () => { message.success('货号搜索上架任务已创建'); setCreateModalVisible(false); queryTaskList(); setCreating(false); },
                    onError: () => { message.error('任务创建失败'); setCreating(false); },
                });
            } else if (createPlatform === 'stockx' && (createTaskType === 'price_down' || createTaskType === 'lightning_price_down')) {
                const isLightning = createTaskType === 'lightning_price_down';
                const accountId = values.accountId;
                const inventoryType = values.inventoryType || 'STANDARD';
                const file = values.excelFile?.[0]?.originFileObj;
                const startPriceDown = () => {
                    const hasExcel = !!file;
                    const listingFetchMode = hasExcel ? (values.listingFetchMode || 'all') : 'all';
                    const payload: Record<string, any> = {
                        accountId, inventoryType, hasExcel,
                        interval: values.interval || 1800,
                        listingFetchMode,
                        processOutsideExcel: hasExcel
                            ? (listingFetchMode === 'all' && (values.processOutsideExcel || false))
                            : true,
                        unprofitableAction: values.unprofitableAction || 'markup',
                    };
                    if (isLightning) {
                        payload.lightningDiffThreshold = values.lightningDiffThreshold ?? 50;
                        payload.noLightningAction = values.noLightningAction || 'delist';
                    }
                    doPostRequest(isLightning ? TASK_API.STOCKX_START_LIGHTNING_PRICE_DOWN : TASK_API.STOCKX_START_EXCEL_PRICE_DOWN, payload, {
                        onSuccess: () => { message.success(isLightning ? '闪电压价任务已创建' : '压价任务已创建'); setCreateModalVisible(false); queryTaskList(); },
                        onFinally: () => setCreating(false),
                    });
                };
                if (file) {
                    const uploadFetchMode = values.listingFetchMode || 'all';
                    doUploadRequestWithParams(TASK_API.STOCKX_UPLOAD_PRICE_DOWN_EXCEL, file, {
                        accountId,
                        inventoryType,
                        taskType: createTaskType,
                        listingFetchMode: uploadFetchMode,
                    }, {
                        onSuccess: (res: any) => {
                            if (res?.success === false) {
                                setCreating(false);
                                return;
                            }
                            startPriceDown();
                        },
                        onError: () => { message.error('Excel上传失败'); setCreating(false); },
                    });
                } else {
                    startPriceDown();
                }
            } else if (createPlatform === 'stockx' && createTaskType === 'fetch_listings') {
                doPostRequest(TASK_API.START_FETCH_LISTINGS, {
                    accountId: values.accountId,
                    inventoryType: values.inventoryType || 'STANDARD',
                }, {
                    onSuccess: () => { message.success('任务已创建'); setCreateModalVisible(false); queryTaskList(); },
                    onFinally: () => setCreating(false),
                });
            } else if (createPlatform === 'stockx' && createTaskType === 'excel_delist') {
                const accountId = values.accountId;
                const inventoryType = values.inventoryType || 'STANDARD';
                const delistMode = values.delistMode || 'excel';
                const file = values.delistExcelFile?.[0]?.originFileObj;
                const startDelist = (mode: 'excel' | 'all') => {
                    doPostRequest(TASK_API.START_DELIST, {accountId, inventoryType, delistMode: mode}, {
                        onSuccess: () => { message.success('下架任务已创建'); setCreateModalVisible(false); queryTaskList(); },
                        onFinally: () => setCreating(false),
                    });
                };
                if (delistMode === 'all') {
                    setCreating(false);
                    Modal.confirm({
                        title: '确认全量下架？',
                        content: `将下架账号 ${accountId} 的全部${inventoryType === 'CUSTODIAL' ? '寄存' : '现货'}挂单，此操作影响范围较大。`,
                        okText: '确认全量下架',
                        okButtonProps: {danger: true},
                        cancelText: '取消',
                        onOk: () => { setCreating(true); startDelist('all'); },
                    });
                    return;
                }
                if (!file) { message.error('请上传下架Excel文件'); setCreating(false); return; }
                doUploadRequestWithParams(TASK_API.UPLOAD_DELIST_EXCEL, file, {accountId, inventoryType}, {
                    onSuccess: (res: any) => {
                        message.success(`已加载${res.data}条下架规则`);
                        startDelist('excel');
                    },
                    onError: () => { message.error('Excel上传失败'); setCreating(false); },
                });
            } else if (createPlatform === 'stockx' && createTaskType === 'fetch_orders') {
                doPostRequest(TASK_API.START_FETCH_ORDERS, {
                    accountId: values.accountId,
                    orderTypes: values.orderTypes || [],
                }, {
                    onSuccess: () => { message.success('获取订单任务已创建'); setCreateModalVisible(false); queryTaskList(); },
                    onFinally: () => setCreating(false),
                });
            } else if (createPlatform === 'stockx' && createTaskType === 'update_custodial_prices') {
                const file = values.custodialPriceExcel?.[0]?.originFileObj;
                if (!file) { message.error('请上传寄存改价Excel'); setCreating(false); return; }
                if (file.size > 10 * 1024 * 1024) { message.error('Excel不能超过10MB'); setCreating(false); return; }
                Modal.confirm({
                    title: '确认修改寄存商品价格',
                    content: `账号：${values.accountId}；文件：${file.name}。仅修改Excel内的寄存挂单为表内目标售价（整数美元），执行一次。已提交的改价不能通过取消撤回。`,
                    okText: '确认改价', cancelText: '取消',
                    onCancel: () => setCreating(false),
                    onOk: () => doUploadRequestWithParams(TASK_API.START_UPDATE_CUSTODIAL_PRICES,
                        file, {accountId: values.accountId}, {
                            onSuccess: (res: any) => {
                                setCreating(false);
                                if (!res.success) { message.error(res.errorMsg || '寄存改价任务创建失败'); return; }
                                message.success('寄存改价任务已创建');
                                setCreateModalVisible(false);
                                queryTaskList();
                            },
                            onError: () => { message.error('寄存改价Excel上传失败'); setCreating(false); },
                        }),
                });
            } else if (createPlatform === 'stockx' && createTaskType === 'fetch_shipments') {
                doPostRequest(TASK_API.START_FETCH_SHIPMENTS, {
                    accountId: values.accountId,
                    shipmentTypes: values.shipmentTypes || [],
                }, {
                    onSuccess: () => { message.success('获取货运信息任务已创建'); setCreateModalVisible(false); queryTaskList(); },
                    onFinally: () => setCreating(false),
                });
            } else if (createPlatform === 'stockx' && createTaskType === 'purchase') {
                const operation = values.purchaseOperation || 'bids';
                if (operation === 'create_bids') {
                    const file = values.createBidsExcelFile?.[0]?.originFileObj;
                    if (!file) { message.error('请上传创建出价Excel文件'); setCreating(false); return; }
                    doUploadRequestWithParams(TASK_API.START_CREATE_BIDS, file,
                        {
                            accountId: values.accountId,
                            feeMonitorEnabled: String(Boolean(values.bidFeeMonitorEnabled)),
                            merchantFeeRate: String(values.bidMerchantFeeRate ?? 0.07),
                            minMerchantFee: String(values.bidMinMerchantFee ?? 5.79),
                            transferFeeRate: String(values.bidTransferFeeRate ?? 0.03),
                        }, {
                            onSuccess: (res: any) => {
                                if (!res.success) {
                                    message.error(res.errorMsg || '创建出价任务创建失败');
                                    setCreating(false);
                                    return;
                                }
                                message.success('创建出价任务已创建');
                                setCreateModalVisible(false);
                                queryTaskList();
                                setCreating(false);
                            },
                            onError: () => { message.error('创建出价Excel上传失败'); setCreating(false); },
                        });
                } else if (operation === 'update_bids') {
                    const file = values.updateBidsExcelFile?.[0]?.originFileObj;
                    if (!file) { message.error('请上传修改出价Excel文件'); setCreating(false); return; }
                    doUploadRequestWithParams(TASK_API.START_UPDATE_BIDS, file,
                        {
                            accountId: values.accountId,
                            interval: values.updateBidsInterval || 300,
                            feeMonitorEnabled: String(Boolean(values.bidFeeMonitorEnabled)),
                            merchantFeeRate: String(values.bidMerchantFeeRate ?? 0.07),
                            minMerchantFee: String(values.bidMinMerchantFee ?? 5.79),
                            transferFeeRate: String(values.bidTransferFeeRate ?? 0.03),
                            processOutsideExcel: String(Boolean(values.bidFeeMonitorEnabled && values.processOutsideExcel)),
                        }, {
                            onSuccess: (res: any) => {
                                if (!res.success) {
                                    message.error(res.errorMsg || '修改出价任务创建失败');
                                    setCreating(false);
                                    return;
                                }
                                message.success('修改出价任务已创建');
                                setCreateModalVisible(false);
                                queryTaskList();
                                setCreating(false);
                            },
                            onError: () => { message.error('修改出价Excel上传失败'); setCreating(false); },
                        });
                } else if (operation === 'delete_bids') {
                    const deleteMode = values.deleteBidsMode || 'all';
                    const file = values.deleteBidsExcelFile?.[0]?.originFileObj;
                    if (deleteMode === 'style_ids' && !file) {
                        message.error('请上传待撤销货号Excel');
                        setCreating(false);
                        return;
                    }
                    setCreating(false);
                    Modal.confirm({
                        title: deleteMode === 'style_ids'
                            ? '确认撤销指定货号出价？'
                            : '确认撤销所有出价？',
                        content: deleteMode === 'style_ids'
                            ? `将按Excel货号精确匹配账号 ${values.accountId} 的当前有效出价，同一货号下的全部尺码出价都会撤销。`
                            : `将撤销账号 ${values.accountId} 当前的全部有效出价。任务启动后仍可在任务列表中取消。`,
                        okText: deleteMode === 'style_ids' ? '确认按货号撤销' : '确认全部撤销',
                        okButtonProps: {danger: true},
                        cancelText: '取消',
                        onOk: () => {
                            setCreating(true);
                            if (deleteMode === 'style_ids') {
                                doUploadRequestWithParams(TASK_API.START_DELETE_BIDS, file,
                                    {accountId: values.accountId}, {
                                        onSuccess: (res: any) => {
                                            if (!res.success) {
                                                message.error(res.errorMsg || '按货号撤销出价任务创建失败');
                                                setCreating(false);
                                                return;
                                            }
                                            message.success('按货号撤销出价任务已创建');
                                            setCreateModalVisible(false);
                                            queryTaskList();
                                            setCreating(false);
                                        },
                                        onError: () => {
                                            message.error('待撤销货号Excel上传失败');
                                            setCreating(false);
                                        },
                                    });
                                return;
                            }
                            doPostRequest(TASK_API.START_PURCHASE, {
                                accountId: values.accountId,
                                operation,
                            }, {
                                onSuccess: () => {
                                    message.success('撤销全部出价任务已创建');
                                    setCreateModalVisible(false);
                                    queryTaskList();
                                },
                                onFinally: () => setCreating(false),
                            });
                        },
                    });
                    return;
                } else {
                    doPostRequest(TASK_API.START_PURCHASE, {
                        accountId: values.accountId,
                        operation,
                    }, {
                        onSuccess: () => { message.success('购买任务已创建'); setCreateModalVisible(false); queryTaskList(); },
                        onFinally: () => setCreating(false),
                    });
                }
            } else if (createPlatform === 'stockx' && createTaskType === 'purchase_guidance'
                && values.guidanceSearchMode === 'keyword') {
                doPostRequest(TASK_API.START_KEYWORD_PURCHASE_GUIDANCE, {
                    accountId: values.accountId,
                    keywords: values.guidanceKeywords,
                    sorts: (values.guidanceSorts || ['featured']).join(','),
                    pageCount: values.guidancePageCount || 3,
                    searchType: values.guidanceSearchType || 'shoes',
                }, {
                    onSuccess: () => { message.success('购买价格参考任务已创建'); setCreateModalVisible(false); queryTaskList(); },
                    onFinally: () => setCreating(false),
                });
            } else if (createPlatform === 'stockx' && createTaskType === 'purchase_guidance') {
                const file = values.purchaseGuidanceExcel?.[0]?.originFileObj;
                if (!file) { message.error('请上传购买价格参考Excel'); setCreating(false); return; }
                doUploadRequestWithParams(TASK_API.START_PURCHASE_GUIDANCE, file, {
                    accountId: values.accountId,
                }, {
                    onSuccess: () => { message.success('购买价格参考任务已创建'); setCreateModalVisible(false); queryTaskList(); setCreating(false); },
                    onError: () => { message.error('Excel上传失败'); setCreating(false); },
                });
            } else if (createPlatform === 'stockx' && createTaskType === 'extend_shipping') {
                doPostRequest(TASK_API.START_SHIPPING_EXTENSION, {
                    accountId: values.accountId,
                }, {
                    onSuccess: () => { message.success('订单延期任务已创建'); setCreateModalVisible(false); queryTaskList(); },
                    onFinally: () => setCreating(false),
                });
            } else if (createPlatform === 'stockx' && createTaskType === 'replenishment') {
                const range = values.soldTimeRange || [];
                doPostRequest(TASK_API.START_REPLENISHMENT, {
                    accountId: values.accountId,
                    soldStartTime: range[0]?.format('YYYY-MM-DD HH:mm:ss'),
                    soldEndTime: range[1]?.format('YYYY-MM-DD HH:mm:ss'),
                }, {
                    onSuccess: () => { message.success('补单任务已创建'); setCreateModalVisible(false); queryTaskList(); },
                    onFinally: () => setCreating(false),
                });
            } else {
                // KC
                doPostRequest(`${TASK_API.START}?taskType=${createTaskType}`, {}, {
                    onSuccess: () => { message.success('任务已创建'); setCreateModalVisible(false); queryTaskList(); },
                    onFinally: () => setCreating(false),
                });
            }
        });
    }

    // ==================== 列定义 ====================

    const columns = [
        {
            title: '平台', dataIndex: 'platform', key: 'platform', width: 80,
            render: (platform: string) => ({ stockx: 'StockX', kickscrew: 'KC', ebay: 'eBay' }[platform] || platform),
        },
        {
            title: '任务类型', dataIndex: 'taskType', key: 'type', width: 120,
            render: (taskType: string) => TASK_TYPE_LABELS[taskType] || taskType,
        },
        {
            title: '账号', dataIndex: 'accountName', key: 'accountName', width: 90,
            render: (name: string) => name || '-',
        },
        {
            title: '开始时间', dataIndex: 'startTime', key: 'startTime', width: 160,
        },
        {
            title: '结束时间', dataIndex: 'endTime', key: 'endTime', width: 160,
        },
        {
            title: '耗时', dataIndex: 'cost', key: 'cost', width: 100,
        },
        {
            title: '状态', dataIndex: 'status', key: 'status', width: 220,
            render: (status: string, record: TaskRecord) => {
                const statusMap: Record<string, {text: string, color: string}> = {
                    'running': {text: '运行中', color: 'blue'},
                    '运行中': {text: '运行中', color: 'blue'},
                    'success': {text: '成功', color: 'green'},
                    '执行成功': {text: '成功', color: 'green'},
                    'failed': {text: '失败', color: 'red'},
                    '执行失败': {text: '失败', color: 'red'},
                    'paused': {text: '已暂停', color: 'orange'},
                    '已暂停': {text: '已暂停', color: 'orange'},
                    'cancel': {text: '已取消', color: 'gray'},
                    '已取消': {text: '已取消', color: 'gray'},
                    '已搁置': {text: '已搁置', color: 'orange'},
                };
                const info = statusMap[status] || {text: status, color: 'default'};
                const node = <span style={{color: info.color, fontWeight: 500}}>{info.text}</span>;
                const reason = formatTaskReason(record);
                const failed = status === 'failed' || status === '执行失败';
                if (failed && reason) {
                    return <Space direction="vertical" size={0} style={{maxWidth: 210}}>
                        {node}
                        <Tooltip title={reason}>
                            <Typography.Text type="secondary" ellipsis style={{maxWidth: 210}}>
                                {reason}
                            </Typography.Text>
                        </Tooltip>
                    </Space>;
                }
                return reason ? <Tooltip title={reason}>{node}</Tooltip> : node;
            }
        },
        {
            title: '操作统计', key: 'operationCounts', width: 190,
            render: (_: any, record: TaskRecord) => {
                if (record.taskType === 'purchase' && record.attributes) {
                    try {
                        const attrs = JSON.parse(record.attributes);
                        if (attrs.operation === 'create_bids') {
                            return <Space size={[0, 4]} wrap aria-label="创建出价任务数量">
                                <Tag color={attrs.submitted > 0 ? 'green' : undefined}>已提交 {attrs.submitted ?? 0}</Tag>
                                <Tag color={attrs.skipped > 0 ? 'blue' : undefined}>跳过 {attrs.skipped ?? 0}</Tag>
                                <Tag color={attrs.failed > 0 ? 'red' : undefined}>失败 {attrs.failed ?? 0}</Tag>
                                {(attrs.pending ?? 0) > 0 && <Tag color="gold">待提交 {attrs.pending ?? 0}</Tag>}
                            </Space>;
                        }
                        if (attrs.operation === 'delete_bids') {
                            const targeted = attrs.deleteMode === 'style_ids';
                            return <Space size={[0, 4]} wrap aria-label="撤销出价任务数量">
                                <Tag color={attrs.deleted > 0 ? 'green' : undefined}>已撤销 {attrs.deleted ?? 0}</Tag>
                                <Tag color={(attrs.remaining ?? 0) > 0 ? 'gold' : undefined}>剩余 {attrs.remaining ?? 0}</Tag>
                                <Tag color={attrs.failed > 0 ? 'red' : undefined}>失败 {attrs.failed ?? 0}</Tag>
                                {targeted && <Tag color={(attrs.unmatchedStyleCount ?? 0) > 0 ? 'orange' : undefined}>
                                    未匹配货号 {attrs.unmatchedStyleCount ?? 0}
                                </Tag>}
                            </Space>;
                        }
                    } catch { /* 回退到通用操作计数 */ }
                }
                return <TaskOperationCounts
                    priceDownCount={record.priceDownCount}
                    listingCount={record.listingCount}
                    delistCount={record.delistCount}
                    pendingOperationCount={record.pendingOperationCount}
                />;
            },
        },
        {
            title: '进度', key: 'progress', width: 190,
            render: (_: any, record: TaskRecord) => {
                if (record.taskType === 'purchase' && record.attributes) {
                    try {
                        const attrs = JSON.parse(record.attributes);
                        if (attrs.operation === 'create_bids') {
                            const tip = `已提交 ${attrs.submitted ?? 0} | 跳过 ${attrs.skipped ?? 0} | 失败 ${attrs.failed ?? 0} | 待提交 ${attrs.pending ?? 0}`;
                            const taskSucceeded = record.status === 'success' || record.status === '执行成功';
                            return <Tooltip title={tip}>
                                <span style={{cursor: 'pointer', lineHeight: 1.3, display: 'inline-block'}}>
                                    {attrs.stage || (taskSucceeded ? '已完成' : '准备中')}<br/>
                                    已处理 {attrs.processed ?? (taskSucceeded ? (attrs.total ?? 0) : 0)}/{attrs.total ?? 0}<br/>
                                    {attrs.modelTotal == null ? '货号 -' : <>货号 {attrs.modelsResolved ?? 0}/{attrs.modelTotal ?? 0}</>}
                                </span>
                            </Tooltip>;
                        }
                        if (attrs.operation === 'delete_bids') {
                            const targeted = attrs.deleteMode === 'style_ids';
                            const tip = targeted
                                ? `指定货号 ${attrs.targetStyleCount ?? 0} | 已匹配 ${attrs.matchedStyleCount ?? 0} | 未匹配 ${attrs.unmatchedStyleCount ?? 0} | 已扫描出价 ${attrs.scanned ?? 0}`
                                : `总数 ${attrs.total ?? 0} | 已处理 ${attrs.processed ?? 0} | 已撤销 ${attrs.deleted ?? 0} | 失败 ${attrs.failed ?? 0}`;
                            return <Tooltip title={tip}>
                                <span style={{cursor: 'pointer', lineHeight: 1.3, display: 'inline-block'}}>
                                    {attrs.stage || '准备中'}<br/>
                                    {targeted && <>货号 {attrs.matchedStyleCount ?? 0}/{attrs.targetStyleCount ?? 0}<br/></>}
                                    剩余 {attrs.remaining ?? 0}<br/>
                                    已撤销 {attrs.deleted ?? 0} · 失败 {attrs.failed ?? 0}
                                </span>
                            </Tooltip>;
                        }
                    } catch { return '-'; }
                }
                if (record.taskType === 'purchase_guidance' && record.attributes) {
                    try {
                        const attrs = JSON.parse(record.attributes);
                        let keywordMode = false;
                        try { keywordMode = JSON.parse(record.params || '{}').searchMode === 'keyword'; } catch { /* 默认货号模式 */ }
                        const tip = attrs.detail || (keywordMode ? '关键字搜索' : '货号Excel');
                        return <Tooltip title={tip}>
                            <span style={{cursor: 'pointer', lineHeight: 1.3, display: 'inline-block'}}>
                                {keywordMode ? '搜索' : '已处理'} {attrs.processed ?? 0}/{attrs.total ?? 0}{keywordMode ? ' 页' : ''}<br/>
                                成功 {attrs.succeeded ?? 0}
                            </span>
                        </Tooltip>;
                    } catch { return '-'; }
                }
                if (record.taskType === 'listing' && record.attributes) {
                    try {
                        const attrs = JSON.parse(record.attributes);
                        const tip = `${attrs.detail || ''} | 搜索进度 ${attrs.progress ?? 0}%`;
                        return <Tooltip title={tip}>
                            <span style={{cursor: 'pointer', lineHeight: 1.3, display: 'inline-block'}}>
                                已提交上架 {attrs.listed ?? 0}
                                {attrs.processed != null && <><br/>已处理 {attrs.processed}</>}
                                {attrs.keywordTotal != null && <><br/>词 {attrs.keywordIdx ?? 0}/{attrs.keywordTotal}</>}
                            </span>
                        </Tooltip>;
                    } catch { return '-'; }
                }
                if (record.taskType === 'update_custodial_prices' && record.attributes) {
                    try {
                        const attrs = JSON.parse(record.attributes);
                        return <Tooltip title={`跳过 ${attrs.skipped ?? 0} | 未确认 ${attrs.unconfirmed ?? 0}`}>
                            <span>成功 {attrs.success ?? 0}<br/>失败 {attrs.failed ?? 0}</span>
                        </Tooltip>;
                    } catch { return '-'; }
                }
                if (record.taskType === 'ebay_fetch_listings' && record.attributes) {
                    try {
                        const attrs = JSON.parse(record.attributes);
                        if (attrs.active == null) {
                            return <span>已获取 {attrs.fetched ?? 0}</span>;
                        }
                        return <Tooltip title={`共 ${attrs.total ?? 0} | 其中重新上架出来的 ${attrs.relisted ?? 0}${attrs.viewsAvailable === false ? ' | 浏览人数未获取' : ''}`}>
                            <span style={{cursor: 'pointer', lineHeight: 1.3, display: 'inline-block'}}>
                                在售 {attrs.active ?? 0}<br/>已结束 {attrs.ended ?? 0}
                            </span>
                        </Tooltip>;
                    } catch { return '-'; }
                }
                if (record.taskType === 'ebay_rebind_decoupled' && record.attributes) {
                    try {
                        const attrs = JSON.parse(record.attributes);
                        if (attrs.dryRun) {
                            return <Tooltip title={`扫描在售 ${attrs.scanned ?? 0} | 候选 ${attrs.candidates ?? 0} | 跳过 ${attrs.skipped ?? 0} | 失败 ${attrs.failed ?? 0}`}>
                                <span style={{cursor: 'pointer', lineHeight: 1.3, display: 'inline-block'}}>
                                    演练脱钩 {attrs.confirmed ?? 0}<br/>跳过 {attrs.skipped ?? 0}
                                </span>
                            </Tooltip>;
                        }
                        return <Tooltip title={`扫描在售 ${attrs.scanned ?? 0} | 候选 ${attrs.candidates ?? 0} | 确认脱钩 ${attrs.confirmed ?? 0} | 跳过 ${attrs.skipped ?? 0}`}>
                            <span style={{cursor: 'pointer', lineHeight: 1.3, display: 'inline-block'}}>
                                成功 {attrs.rebound ?? 0}<br/>失败 {attrs.failed ?? 0}
                            </span>
                        </Tooltip>;
                    } catch { return '-'; }
                }
                if ((record.taskType === 'ebay_end_listings' || record.taskType === 'ebay_relist_listings'
                    || record.taskType === 'ebay_set_price' || record.taskType === 'ebay_set_quantity') && record.attributes) {
                    try {
                        const attrs = JSON.parse(record.attributes);
                        const ok = record.taskType === 'ebay_end_listings' ? (attrs.ended ?? 0) + (attrs.alreadyEnded ?? 0)
                            : record.taskType === 'ebay_relist_listings' ? (attrs.relisted ?? 0)
                            : (attrs.changed ?? 0) + (attrs.unchanged ?? 0);
                        const extra = record.taskType === 'ebay_relist_listings' ? ` | 跳过 ${attrs.skipped ?? 0}` : '';
                        return <Tooltip title={`进度 ${attrs.done ?? 0}/${attrs.total ?? 0}${extra}`}>
                            <span style={{cursor: 'pointer', lineHeight: 1.3, display: 'inline-block'}}>
                                成功 {ok}<br/>失败 {attrs.failed ?? 0}
                            </span>
                        </Tooltip>;
                    } catch { return '-'; }
                }
                if (record.taskType === 'ebay_add_tracking' && record.attributes) {
                    try {
                        const attrs = JSON.parse(record.attributes);
                        return <Tooltip title={`订单 ${attrs.total ?? 0} | 已存在跳过 ${attrs.skipped ?? 0}`}>
                            <span style={{cursor: 'pointer', lineHeight: 1.3, display: 'inline-block'}}>
                                成功 {attrs.succeeded ?? 0}<br/>失败 {attrs.failed ?? 0}
                            </span>
                        </Tooltip>;
                    } catch { return '-'; }
                }
                if ((record.taskType === 'ebay_profit_price' || record.taskType === 'ebay_promo_profit_price') && record.attributes) {
                    try {
                        const attrs = JSON.parse(record.attributes);
                        const tip = `${attrs.totalPages ? `第 ${attrs.pages ?? 0}/${attrs.totalPages} 页 | ` : ''}本轮 ${attrs.total ?? 0} | 降价 ${attrs.lowered ?? 0} | 调至盈利 ${attrs.raised ?? 0} | 恢复库存 ${attrs.restored ?? 0} | 得物无价清库存 ${attrs.zeroed ?? 0} | 价格不变 ${attrs.kept ?? 0}${attrs.held ? ` | 表格不动 ${attrs.held}` : ''}${attrs.leadSkus ? ` | 引流 ${attrs.leadSkus}` : ''}${attrs.unrecognized ? ` | 无法识别跳过 ${attrs.unrecognized}` : ''}${attrs.agListings ? ` | AG链接 ${attrs.agListings}` : ''} | 已为0 ${attrs.alreadyZero ?? 0} | 失败 ${attrs.failed ?? 0}${attrs.groupWithdrawn ? ` | 整组无价下架 ${attrs.groupWithdrawn}` : ''}${attrs.removedByEbay ? ` | eBay违规移除 ${attrs.removedByEbay}` : ''}${attrs.relisted ? ` | 含重新上架链接 ${attrs.relisted}` : ''}${attrs.synced ? ` | 同步刊登价 ${attrs.synced}` : ''}`;
                        return <Tooltip title={tip}>
                            <span style={{cursor: 'pointer', lineHeight: 1.3, display: 'inline-block'}}>
                                降价 {attrs.lowered ?? 0}<br/>调至盈利 {attrs.raised ?? 0}
                            </span>
                        </Tooltip>;
                    } catch { return '-'; }
                }
                if ((record.taskType === 'ebay_bulk_listing' || record.taskType === 'ebay_poison_listing') && record.attributes) {
                    try {
                        const attrs = JSON.parse(record.attributes);
                        return <span style={{lineHeight: 1.3, display: 'inline-block'}}>
                            成功 {attrs.succeeded ?? 0}<br/>失败 {attrs.failed ?? 0}
                        </span>;
                    } catch { return '-'; }
                }
                if (record.taskType === 'extend_shipping' && record.attributes) {
                    try {
                        const attrs = JSON.parse(record.attributes);
                        const tip = `扫描 ${attrs.scanned ?? 0} | 已延期 ${attrs.alreadyExtended ?? 0} | 跳过 ${attrs.skipped ?? 0}`;
                        return <Tooltip title={tip}>
                            <span style={{cursor: 'pointer', lineHeight: 1.3, display: 'inline-block'}}>
                                成功 {attrs.extended ?? 0}<br/>失败 {attrs.failed ?? 0}
                            </span>
                        </Tooltip>;
                    } catch { return '-'; }
                }
                if (record.taskType === 'replenishment' && record.attributes) {
                    try {
                        const attrs = JSON.parse(record.attributes);
                        const tip = `扫描售出 ${attrs.scanned ?? 0} | 跳过 ${attrs.skipped ?? 0}`;
                        return <Tooltip title={tip}>
                            <span style={{cursor: 'pointer', lineHeight: 1.3, display: 'inline-block'}}>
                                符合利润 {attrs.profitable ?? 0}笔<br/>提交 {attrs.listingQuantity ?? 0}件
                            </span>
                        </Tooltip>;
                    } catch { return '-'; }
                }
                if (record.round == null) return '-';
                if (record.taskType === 'fetch_orders') {
                    return <Tooltip title="跨订单分类累计完成页数；失败原因中的页码是当前订单分类内页码">
                        <span>累计 {record.round} 页</span>
                    </Tooltip>;
                }
                const unitMap: Record<string, string> = {
                    fetch_listings: '页',
                    fetch_shipments: '页',
                    update_custodial_prices: '条',
                    excel_delist: '批',
                    purchase: '页',
                };
                let unit = unitMap[record.taskType] || '轮';
                if (record.taskType === 'purchase' && record.params) {
                    try {
                        const operation = JSON.parse(record.params).operation;
                        if (operation === 'create_bids') unit = '批';
                        if (operation === 'delete_bids') unit = '轮';
                    } catch { /* 保留默认单位 */ }
                }
                return `第${record.round}${unit}`;
            },
        },
        {
            title: '操作', key: 'action', width: 310,
            render: (_: any, record: TaskRecord) => (
                <Space size={0} wrap>
                    <Button type="link" size="small" onClick={() => { setSelectedTaskId(record.id); setSelectedTaskRecord(record); setTaskItemModalVisible(true); }}>
                        明细
                    </Button>
                    {record.params && (
                        <Button type="link" size="small" onClick={() => {
                            try { setParamsModalData(JSON.parse(record.params)); } catch { setParamsModalData({raw: record.params}); }
                            setParamsModalVisible(true);
                        }}>参数</Button>
                    )}
                    {(record.taskType === 'price_down' || record.taskType === 'lightning_price_down') && record.platform === 'stockx' && (() => {
                        try { return JSON.parse(record.params || '{}').hasExcel !== false; }
                        catch { return true; }
                    })() && (
                        <Button type="link" size="small" onClick={() => {
                            try {
                                const p = JSON.parse(record.params || '{}');
                                const isLightning = record.taskType === 'lightning_price_down';
                                doGetRequest(TASK_API.STOCKX_PRICE_DOWN_EXCEL_DATA, {taskId: record.id, accountId: record.accountName, inventoryType: p.inventoryType || 'STANDARD'}, {
                                    onSuccess: (res: any) => {
                                        setPreviewData(res.data || []);
                                        setPreviewTitle(`${record.accountName} ${(p.inventoryType === 'CUSTODIAL' ? '寄存' : '现货')} ${isLightning ? '闪电压价' : '压价'}Excel`);
                                        const cols: any[] = [
                                            {title: '货号', dataIndex: 'styleId', key: 'styleId'},
                                            {title: '尺码', dataIndex: 'size', key: 'size'},
                                            {title: '最低价($)', dataIndex: 'minPrice', key: 'minPrice', render: (v: number) => v === -1 ? '跳过' : `$${v}`},
                                        ];
                                        if (!isLightning) {
                                            cols.push({title: '压价类型', dataIndex: 'priceDownType', key: 'priceDownType', render: (v: string) => ({default: '默认', poison: '得物', poison_35: '得物3.5'}[v] || v)});
                                        }
                                        setPreviewColumns(cols);
                                        setPreviewVisible(true);
                                    }
                                });
                            } catch {}
                        }}>Excel</Button>
                    )}
                    {record.taskType === 'excel_delist' && record.platform === 'stockx' && (() => {
                        try { return JSON.parse(record.params || '{}').delistMode !== 'all'; }
                        catch { return true; }
                    })() && (
                        <Button type="link" size="small" onClick={() => {
                            try {
                                const p = JSON.parse(record.params || '{}');
                                doGetRequest(TASK_API.DELIST_EXCEL_DATA, {accountId: record.accountName, inventoryType: p.inventoryType || 'STANDARD'}, {
                                    onSuccess: (res: any) => {
                                        setPreviewData(res.data || []);
                                        setPreviewTitle(`${record.accountName} ${(p.inventoryType === 'CUSTODIAL' ? '寄存' : '现货')} 下架Excel`);
                                        setPreviewColumns([
                                            {title: 'listingId', dataIndex: 'listingId', key: 'listingId'},
                                            {title: '货号', dataIndex: 'styleId', key: 'styleId'},
                                            {title: '尺码', dataIndex: 'size', key: 'size'},
                                        ]);
                                        setPreviewVisible(true);
                                    }
                                });
                            } catch {}
                        }}>Excel</Button>
                    )}
                    {(record.status === 'running' || record.status === '运行中')
                        && record.taskType !== 'extend_shipping' && record.taskType !== 'replenishment' && (
                        <Popconfirm title="确认终止此任务？" onConfirm={() => handleCancelTask(record)} okText="确定" cancelText="取消">
                            <Button type="link" size="small" style={{color: '#faad14'}}>终止</Button>
                        </Popconfirm>
                    )}
                    {(record.status === 'paused' || record.status === '已暂停') && (
                        <Popconfirm
                            title="继续执行这个任务？"
                            description="将复用原任务ID和已完成进度；若仍被StockX限流，任务会再次暂停。"
                            onConfirm={() => handleResumeTask(record)} okText="继续执行" cancelText="取消"
                        >
                            <Button type="link" size="small">继续</Button>
                        </Popconfirm>
                    )}
                    {record.rerunnable && record.status !== 'running' && record.status !== '运行中' && (
                        <Popconfirm
                            title="确认重跑此任务？"
                            description="将复制原平台、账号和任务参数，创建一个新的任务记录。"
                            onConfirm={() => handleRerunTask(record)} okText="创建并执行" cancelText="取消"
                        >
                            <Button type="link" size="small" icon={<RedoOutlined/>}>重跑</Button>
                        </Popconfirm>
                    )}
                    {record.status !== 'running' && record.status !== '运行中' && (
                        <Popconfirm title="确认删除" description="将删除任务及所有明细数据" onConfirm={() => handleDeleteTask(record)} okText="确定" cancelText="取消">
                            <Button type="link" size="small" danger>删除</Button>
                        </Popconfirm>
                    )}
                </Space>
            ),
        }
    ];

    // ==================== 新建任务表单 ====================

    const SIZE_BUCKET_LABELS = ['≤35', '≤39.5', '≤44', '≤47.5', '>47.5'];
    const profitNumber = (min: number, label: string) => [
        {required: true, message: `请输入${label}`},
        {type: 'number' as const, min, max: 100000, message: `请输入${min}到100000之间的数字`},
    ];

    // eBay盈利改价：AG/非AG 各 5 段尺码运费 + 得物价两档盈利 + 可选广告费率调整、低价引流 + 表格（含「不动」）。
    const renderEbayProfitRuleFields = () => <>
        {(['agFreights', 'nonAgFreights'] as const).map((name) => (
            <Form.Item key={name} label={name === 'agFreights' ? 'AG运费' : '非AG运费'} required
                       extra={name === 'agFreights'
                           ? '按EU尺码分段，人民币；有正品保证(AG)的链接用这一行'
                           : '无AG、或AG查询失败的链接用这一行；特殊货号运费在「特殊货号 → eBay特殊运费」里维护（优先于这里）'}>
                <Space wrap>
                    {SIZE_BUCKET_LABELS.map((bucket, i) => (
                        <Form.Item key={bucket} name={[name, i]} noStyle initialValue={25}
                                   rules={profitNumber(0, `${bucket}运费`)}>
                            <InputNumber min={0} max={100000} precision={2} addonBefore={bucket} style={{width: 150}}/>
                        </Form.Item>
                    ))}
                </Space>
            </Form.Item>
        ))}
        <Form.Item label="目标盈利" required
                   extra="得物价 ≤ 阈值用第一档，否则用第二档；利润 = 到手美元 × 汇率 − 得物价 − 运费，有得物价时直接调到刚好盈利的最低价，只有得物没价格才将库存置0">
            <Space wrap>
                <Form.Item name="profitThreshold" noStyle rules={profitNumber(0, '得物价阈值')}>
                    <InputNumber min={0} max={100000} precision={2} addonBefore="得物价阈值" addonAfter="元"
                                 style={{width: 220}}/>
                </Form.Item>
                <Form.Item name="profitLow" noStyle rules={profitNumber(-100000, '≤阈值的目标盈利')}>
                    <InputNumber min={-100000} max={100000} precision={2} addonBefore="≤阈值" addonAfter="元"
                                 style={{width: 190}}/>
                </Form.Item>
                <Form.Item name="profitHigh" noStyle rules={profitNumber(-100000, '>阈值的目标盈利')}>
                    <InputNumber min={-100000} max={100000} precision={2} addonBefore=">阈值" addonAfter="元"
                                 style={{width: 190}}/>
                </Form.Item>
            </Space>
        </Form.Item>
        <Form.Item label="广告费率调整" extra="只调整投了广告的商品（费率>0），调整后低于0按0算；对所有尺码生效">
            <Space>
                <Form.Item name="adRateAdjustEnabled" noStyle valuePropName="checked"><Switch/></Form.Item>
                <Form.Item noStyle shouldUpdate={(a, b) => a.adRateAdjustEnabled !== b.adRateAdjustEnabled}>
                    {({getFieldValue}) => getFieldValue('adRateAdjustEnabled') &&
                        <Form.Item name="adRateAdjust" noStyle rules={[
                            {required: true, message: '请输入调整的百分点'},
                            {type: 'number', min: -100, max: 100, message: '请输入-100到100之间的数字'},
                        ]}>
                            <InputNumber min={-100} max={100} step={0.5} precision={2} addonBefore="±"
                                         addonAfter="百分点" style={{width: 200}}/>
                        </Form.Item>}
                </Form.Item>
            </Space>
        </Form.Item>
        <Form.Item label="低价引流"
                   extra="一条链接有得物价的尺码数 ≥ N 时，得物价最低的一个（同价取尺码小的）用引流盈利；优先级：表格 > 引流 > 两档盈利">
            <Space wrap>
                <Form.Item name="leadEnabled" noStyle valuePropName="checked"><Switch/></Form.Item>
                <Form.Item noStyle shouldUpdate={(a, b) => a.leadEnabled !== b.leadEnabled}>
                    {({getFieldValue}) => getFieldValue('leadEnabled') && <Space wrap>
                        <Form.Item name="leadMinSkuCount" noStyle rules={[
                            {required: true, message: '请输入SKU数量'},
                            {type: 'number', min: 1, max: 100, message: '请输入1到100之间的整数'},
                        ]}>
                            <InputNumber min={1} max={100} precision={0} addonBefore="SKU数 ≥" style={{width: 160}}/>
                        </Form.Item>
                        <Form.Item name="leadProfit" noStyle rules={profitNumber(-100000, '引流目标盈利')}>
                            <InputNumber min={-100000} max={100000} precision={2} addonBefore="引流盈利"
                                         addonAfter="元" style={{width: 210}}/>
                        </Form.Item>
                    </Space>}
                </Form.Item>
            </Space>
        </Form.Item>
        <Form.Item label="活动折扣"
                   extra="商品参加了eBay折扣活动时开启：卖家承担 = 标价 × 折扣 × 卖家承担比例，之后从货款扣回，计入成本；对所有尺码生效">
            <Space wrap>
                <Form.Item name="promoEnabled" noStyle valuePropName="checked"><Switch/></Form.Item>
                <Form.Item noStyle shouldUpdate={(a, b) => a.promoEnabled !== b.promoEnabled}>
                    {({getFieldValue}) => getFieldValue('promoEnabled') && <Space wrap>
                        <Form.Item name="promoDiscountPercent" noStyle initialValue={15} rules={[
                            {required: true, message: '请输入活动折扣'},
                            {type: 'number', min: 0.01, max: 99.99, message: '活动折扣请输入0.01到99.99之间的数字'},
                        ]}>
                            <InputNumber min={0.01} max={99.99} step={1} precision={2} addonBefore="折扣"
                                         addonAfter="%" style={{width: 180}}/>
                        </Form.Item>
                        <Form.Item name="promoSellerSharePercent" noStyle initialValue={70} rules={[
                            {required: true, message: '请输入卖家承担比例'},
                            {type: 'number', min: 0, max: 100, message: '卖家承担比例请输入0到100之间的数字'},
                        ]}>
                            <InputNumber min={0} max={100} step={5} precision={2} addonBefore="卖家承担"
                                         addonAfter="%" style={{width: 200}}/>
                        </Form.Item>
                    </Space>}
                </Form.Item>
            </Space>
        </Form.Item>
        <Form.Item name="ebayProfitExcel" label="按货号/尺码设置" valuePropName="fileList"
                   getValueFromEvent={(e: any) => e?.fileList}
                   extra={<ExcelFieldHint
                       requiredFields={['货号或物品编号', '目标盈利']}
                       optionalFields={['尺码']}
                       note="选填；目标盈利填数字，或填「不动」：这些尺码价格、库存都不改。匹配：物品编号+尺码 > 物品编号 > 货号+尺码 > 货号。"
                   />}>
            <Upload accept=".xlsx,.xls" maxCount={1} beforeUpload={() => false}>
                <Button icon={<UploadOutlined/>}>选择 Excel</Button>
            </Upload>
        </Form.Item>
        <div style={{margin: `0 0 24px ${CREATE_FORM_LABEL_WIDTH}px`}}>
            <Button href={TASK_API.EBAY_PROFIT_RULE_TEMPLATE} icon={<DownloadOutlined/>}>下载模板</Button>
        </div>
    </>;

    const renderCreateForm = () => {
        if (createPlatform === 'ebay' && createTaskType === 'ebay_bulk_listing') {
            return <>
                {/* 已按产品要求移除独立说明行，避免配置区出现右侧悬空文本块。 */}
                <Form.Item name="ebayRegion" label="发货区域" initialValue="hk"
                           extra="港区与美区使用不同的发货地址和运输政策；两个区域的SKU互相独立，不会覆盖对方的商品">
                    <Radio.Group>
                        <Radio.Button value="hk">港区</Radio.Button>
                        <Radio.Button value="us">美区</Radio.Button>
                    </Radio.Group>
                </Form.Item>
                <Form.Item name="ebayListingExcel" label="上架Excel" valuePropName="fileList"
                           getValueFromEvent={(e: any) => e?.fileList}
                           rules={[{required: true, message: '请上传eBay批量上架Excel'}]}
                           extra={<ExcelFieldHint
                               requiredFields={['货号', '尺码', '数量', '上架价格(USD)']}
                               optionalFields={['标题', '品牌', '描述', '图片链接', '颜色', '配色', '鞋面材质', '性别', '分类ID']}
                               note="尺码格式：USM10、USW8.5、EU42.5。不填商品资料时优先复用本地缓存，冷数据只查询KC一次。"
                           />}>
                    <Upload accept=".xlsx,.xls" maxCount={1} beforeUpload={() => false}>
                        <Button icon={<UploadOutlined/>}>选择 Excel</Button>
                    </Upload>
                </Form.Item>
                <div style={{margin: `0 0 24px ${CREATE_FORM_LABEL_WIDTH}px`}}>
                    <Button href={TASK_API.EBAY_BULK_LISTING_TEMPLATE} icon={<DownloadOutlined/>}>
                        下载eBay模板
                    </Button>
                </div>
            </>;
        }

        if (createPlatform === 'ebay' && createTaskType === 'ebay_poison_listing') {
            return <>
                <Form.Item name="ebayRegion" label="发货区域" initialValue="hk"
                           extra="港区与美区使用不同的发货地址和运输政策；两个区域的SKU互相独立，不会覆盖对方的商品">
                    <Radio.Group>
                        <Radio.Button value="hk">港区</Radio.Button>
                        <Radio.Button value="us">美区</Radio.Button>
                    </Radio.Group>
                </Form.Item>
                <Form.Item name="ebayPoisonListingExcel" label="货号Excel" valuePropName="fileList"
                           getValueFromEvent={(e: any) => e?.fileList}
                           rules={[{required: true, message: '请上传货号Excel'}]}
                           extra={<ExcelFieldHint
                               requiredFields={['货号']}
                               note="得物有价格的尺码全部上架，每个尺码1件；上架价(USD) = 得物价 × 1.25 ÷ 6.6 + 50，例如得物¥500 → $144.70。商品资料自动获取。"
                           />}>
                    <Upload accept=".xlsx,.xls" maxCount={1} beforeUpload={() => false}>
                        <Button icon={<UploadOutlined/>}>选择 Excel</Button>
                    </Upload>
                </Form.Item>
                <div style={{margin: `0 0 24px ${CREATE_FORM_LABEL_WIDTH}px`}}>
                    <Button href={TASK_API.EBAY_POISON_LISTING_TEMPLATE} icon={<DownloadOutlined/>}>
                        下载货号模板
                    </Button>
                </div>
            </>;
        }

        if (createPlatform === 'ebay' && createTaskType === 'ebay_rebind_decoupled') {
            return <>
                <Form.Item name="ebayRebindMaxCount" label="单次处理上限" initialValue={0}
                           rules={[{type: 'number', min: 0, max: 5000, message: '请输入0到5000的整数'}]}
                           extra="0 表示处理全部确认脱钩的刊登；如果想分批清理可填如 100 或 300">
                    <InputNumber min={0} max={5000} precision={0} addonAfter="条" style={{width: 200}}/>
                </Form.Item>
                <Form.Item name="ebayRebindDryRun" label="仅演练扫描" valuePropName="checked" initialValue={false}
                           extra="开启后只扫描并核验哪些在售刊登已脱钩，不下架也不重发布。正式执行时会先同步实时价和库存回 offer，再按10条/批下架原刊登并立即用 Inventory API 重新发布（生成新刊登号）">
                    <Switch checkedChildren="演练" unCheckedChildren="正式执行"/>
                </Form.Item>
            </>;
        }

        if (createPlatform === 'ebay' && createTaskType === 'ebay_fetch_listings') {
            return <>
                <Form.Item name="ebayListingScope" label="刊登范围" initialValue="active"
                           extra="已结束：eBay只能查到最近119天内结束的刊登">
                    <Radio.Group>
                        <Radio.Button value="active">在售</Radio.Button>
                        <Radio.Button value="ended">已结束</Radio.Button>
                        <Radio.Button value="all">全部</Radio.Button>
                    </Radio.Group>
                </Form.Item>
                <Form.Item name="ebayViewDays" label="浏览人数" initialValue={30}
                           rules={[
                               {required: true, message: '请输入天数'},
                               {type: 'number', min: 1, max: 90, message: 'eBay最多提供最近90天的浏览数据'},
                           ]}
                           extra="导出一张表，一个尺码一行，每行带上链接的品牌、货号、库存、剩余时间、浏览、收藏、售出、价格区间等；在「新价格」列填上价格即可直接用于「指定尺码改价」">
                    <InputNumber min={1} max={90} precision={0} addonBefore="最近" addonAfter="天" style={{width: 200}}/>
                </Form.Item>
            </>;
        }

        if (createPlatform === 'ebay' && EBAY_MANAGE_UPLOADS[createTaskType]) {
            const config = EBAY_MANAGE_UPLOADS[createTaskType];
            return <>
                <Form.Item name="ebayManageExcel" label="Excel" valuePropName="fileList"
                           getValueFromEvent={(e: any) => e?.fileList}
                           rules={[{required: true, message: '请上传Excel'}]}
                           extra={<ExcelFieldHint
                               requiredFields={config.requiredFields}
                               optionalFields={config.optionalFields}
                               note={config.note}
                           />}>
                    <Upload accept=".xlsx,.xls" maxCount={1} beforeUpload={() => false}>
                        <Button icon={<UploadOutlined/>}>选择 Excel</Button>
                    </Upload>
                </Form.Item>
                <div style={{margin: `0 0 24px ${CREATE_FORM_LABEL_WIDTH}px`}}>
                    <Button href={config.template} icon={<DownloadOutlined/>}>
                        下载模板
                    </Button>
                </div>
            </>;
        }

        if (createPlatform === 'ebay' && createTaskType === 'ebay_add_tracking') {
            return <>
                <Form.Item name="ebayTrackingExcel" label="追踪号码Excel" valuePropName="fileList"
                           getValueFromEvent={(e: any) => e?.fileList}
                           rules={[{required: true, message: '请上传追踪号码Excel'}]}
                           extra={<ExcelFieldHint
                               requiredFields={['订单编号', '追踪号码']}
                               optionalFields={['物流公司（默认FedEx）']}
                               note="提交后订单标记为已发货，追踪详情会同步给买家；同一订单写多行即可添加多个追踪号码，已存在的追踪号码自动跳过。"
                           />}>
                    <Upload accept=".xlsx,.xls" maxCount={1} beforeUpload={() => false}>
                        <Button icon={<UploadOutlined/>}>选择 Excel</Button>
                    </Upload>
                </Form.Item>
                <div style={{margin: `0 0 24px ${CREATE_FORM_LABEL_WIDTH}px`}}>
                    <Button href={TASK_API.EBAY_TRACKING_TEMPLATE} icon={<DownloadOutlined/>}>
                        下载追踪号码模板
                    </Button>
                </div>
            </>;
        }

        if (createPlatform === 'ebay' && createTaskType === 'ebay_fetch_orders') {
            return <Form.Item name="ebayOrderDays" label="时间范围" initialValue={90}
                              rules={[
                                  {required: true, message: '请输入天数'},
                                  {type: 'number', min: 1, max: 90, message: 'eBay最多只能获取最近90天的订单'},
                              ]}
                              extra="获取全部状态的订单；导出列与eBay卖家中心「下载报告」一致，末尾追加货号、US尺码、EU码、订单日期、发货截止日期">
                <InputNumber min={1} max={90} precision={0} addonBefore="最近" addonAfter="天" style={{width: 200}}/>
            </Form.Item>;
        }

        if (createPlatform === 'ebay' && createTaskType === 'ebay_profit_price') {
            return <>
                <Form.Item name="profitIntervalHours" label="执行间隔"
                           initialValue={1}
                           rules={[
                               {required: true, message: '请输入执行间隔'},
                               {type: 'number', min: 1, max: 168, message: '请输入1到168之间的整数小时'},
                           ]}
                           extra="范围1~168小时；盈利改价、定时改价互斥，需先停止正在运行的改价任务">
                    <InputNumber min={1} max={168} precision={0} addonAfter="小时" style={{width: 160}}/>
                </Form.Item>
                {renderEbayProfitRuleFields()}
            </>;
        }

        if (createPlatform === 'ebay' && createTaskType === 'ebay_price_sync') {
            return <>
                {/* 定时改价说明改为字段级提示，不再渲染独立说明行。 */}
                <Form.Item name="intervalHours" label="执行间隔"
                           initialValue={6}
                           rules={[
                               {required: true, message: '请输入执行间隔'},
                               {type: 'number', min: 1, max: 168, message: '请输入1到168之间的整数小时'},
                           ]}
                           extra="范围1~168小时；同一eBay账号同时只能运行一个改价任务">
                    <InputNumber min={1} max={168} precision={0} addonAfter="小时" style={{width: 160}}/>
                </Form.Item>
                <Form.Item name="priceMultiplier" label="得物价格系数"
                           initialValue={1.1}
                           rules={[
                               {required: true, message: '请输入得物价格系数'},
                               {type: 'number', min: 0.01, max: 100, message: '请输入0.01到100之间的数字'},
                           ]}
                           extra="eBay美元价 = (得物人民币价 × 系数 + 固定加价) ÷ 汇率">
                    <InputNumber min={0.01} max={100} step={0.01} precision={2} addonAfter="倍"
                                 style={{width: 160}}/>
                </Form.Item>
                <Form.Item name="priceAddition" label="固定加价"
                           initialValue={250}
                           rules={[
                               {required: true, message: '请输入固定加价'},
                               {type: 'number', min: 0, max: 100000, message: '请输入0到100000之间的数字'},
                           ]}
                           extra="人民币元，在系数之后加上；例如 (¥100 × 1.1 + ¥250) ÷ 7.3 ≈ $49.32">
                    <InputNumber min={0} max={100000} step={1} precision={2} addonAfter="元"
                                 style={{width: 160}}/>
                </Form.Item>
            </>;
        }

        if (createPlatform === 'stockx' && createTaskType === 'listing') {
            return <>
                <Form.Item name="searchMode" label="搜索方式" initialValue="keyword">
                    <Radio.Group onChange={() => createForm.resetFields(['keywords', 'sorts', 'pageCount', 'searchModelNoExcel'])}>
                        <Radio.Button value="keyword">关键字搜索</Radio.Button>
                        <Radio.Button value="model_no">货号搜索</Radio.Button>
                    </Radio.Group>
                </Form.Item>
                <Form.Item noStyle shouldUpdate={(prev, current) => prev.searchMode !== current.searchMode}>
                    {({getFieldValue}) => {
                        const modelNoSearch = getFieldValue('searchMode') === 'model_no';
                        if (modelNoSearch) {
                            return <Form.Item name="searchModelNoExcel" label="货号Excel"
                                              valuePropName="fileList" getValueFromEvent={(e: any) => e?.fileList}
                                              rules={[{required: true, message: '请上传货号Excel'}]}
                                              extra={<ExcelFieldHint
                                                  requiredFields={['货号']}
                                                  optionalFields={['尺码']}
                                                  note="尺码留空表示处理该货号的全部尺码；每个货号只精确查询目标商品的一页价格。"
                                              />}>
                                <Upload accept=".xlsx,.xls" maxCount={1} beforeUpload={() => false}>
                                    <Button icon={<UploadOutlined/>}>选择 Excel</Button>
                                </Upload>
                            </Form.Item>;
                        }
                        return <>
                            <Form.Item name="keywords" label="关键词"
                                       rules={[{required: true, message: '请输入关键词'}]}
                                       extra="每行一个关键词">
                                <Input.TextArea rows={3} placeholder={"jordan retro\nyeezy slides"}/>
                            </Form.Item>
                            <Form.Item name="sorts" label="排序方式" initialValue={['featured']}>
                                <Select mode="multiple" placeholder="选择排序方式" options={SORT_OPTIONS}/>
                            </Form.Item>
                            <Form.Item name="pageCount" label="查询页数" initialValue={25}>
                                <InputNumber min={1} max={50} style={{width: 120}}/>
                            </Form.Item>
                        </>;
                    }}
                </Form.Item>
                <Form.Item name="searchType" label="搜索类型" initialValue="shoes">
                    <Radio.Group>
                        <Radio.Button value="shoes">鞋类</Radio.Button>
                        <Radio.Button value="clothes">服饰</Radio.Button>
                    </Radio.Group>
                </Form.Item>
                <Form.Item name="maxListCount" label="最大上架数" extra="不填或填0表示不限制">
                    <InputNumber min={0} style={{width: 160}} placeholder="不限"/>
                </Form.Item>
            </>;
        }

        if (createPlatform === 'stockx' && createTaskType === 'model_search') {
            const operation = createForm.getFieldValue('modelSearchOperation') || 'fetch_price';
            return <>
                <Form.Item name="modelSearchOperation" label="操作" initialValue="fetch_price">
                    <Radio.Group onChange={() => {
                        createForm.resetFields(['modelNoExcel']);
                    }}>
                        <Radio.Button value="fetch_price">获取最低价</Radio.Button>
                        <Radio.Button value="create_listing">按指定价格上架</Radio.Button>
                        <Radio.Button value="create_listing_by_model">按货号尺码上架</Radio.Button>
                    </Radio.Group>
                </Form.Item>
                <Form.Item shouldUpdate={(prev, current) => prev.modelSearchOperation !== current.modelSearchOperation} noStyle>
                    {({getFieldValue}) => {
                        const currentOperation = getFieldValue('modelSearchOperation') || operation;
                        const operationHints: Record<string, ExcelFieldHintProps> = {
                            fetch_price: {
                                requiredFields: ['货号', '尺码'],
                                note: '尺码可写 US 9、EU 42.5，也可直接写 9 或 42.5；完成后可导出结果。',
                            },
                            create_listing: {
                                requiredFields: ['variantId', '目标上架价($)', '上架数量'],
                                note: '建议使用“获取最低价”导出的 Excel，其他导出列可以原样保留。',
                            },
                            create_listing_by_model: {
                                requiredFields: ['货号', '尺码', '数量', '上架价格'],
                                note: '系统会自动匹配 variantId 后上架，无需先执行“获取最低价”。',
                            },
                        };
                        const operationHint = operationHints[currentOperation] || operationHints.fetch_price;
                        return <Form.Item name="modelNoExcel" label="Excel文件"
                                          valuePropName="fileList" getValueFromEvent={(e: any) => e?.fileList}
                                          rules={[{required: true, message: '请上传Excel'}]}
                                          extra={<ExcelFieldHint {...operationHint}/>}>
                            <Upload accept=".xlsx,.xls" maxCount={1} beforeUpload={() => false}>
                                <Button icon={<UploadOutlined/>}>选择 Excel</Button>
                            </Upload>
                        </Form.Item>;
                    }}
                </Form.Item>
            </>;
        }

        if (createPlatform === 'stockx' && createTaskType === 'purchase_guidance') {
            return <>
                <Form.Item name="guidanceSearchMode" label="查询方式" initialValue="excel">
                    <Radio.Group>
                        <Radio.Button value="excel">货号Excel</Radio.Button>
                        <Radio.Button value="keyword">关键字搜索</Radio.Button>
                    </Radio.Group>
                </Form.Item>
                <Form.Item noStyle shouldUpdate={(prev, cur) => prev.guidanceSearchMode !== cur.guidanceSearchMode}>
                    {({getFieldValue}) => getFieldValue('guidanceSearchMode') === 'keyword' ? <>
                        <Form.Item name="guidanceKeywords" label="关键词"
                                   rules={[{required: true, whitespace: true, message: '请输入关键词'}]}
                                   extra="每行一个关键词；返回搜索结果中每个商品的全部尺码及 variantId，只查询行情不会出价。">
                            <Input.TextArea rows={3} placeholder={"onitsuka tiger\nfear of god essentials hoodie"}/>
                        </Form.Item>
                        <Form.Item name="guidanceSorts" label="排序方式" initialValue={['featured']}
                                   rules={[{required: true, type: 'array', min: 1, message: '请选择排序方式'}]}>
                            <Select mode="multiple" placeholder="选择排序方式" options={SORT_OPTIONS}/>
                        </Form.Item>
                        <Form.Item name="guidancePageCount" label="查询页数" initialValue={3}
                                   extra="每页约40个商品，每个商品的每个尺码都会查询成交记录，页数越多耗时越长。">
                            <InputNumber min={1} max={50} style={{width: 120}}/>
                        </Form.Item>
                        <Form.Item name="guidanceSearchType" label="搜索类型" initialValue="shoes">
                            <Radio.Group>
                                <Radio.Button value="shoes">鞋类</Radio.Button>
                                <Radio.Button value="clothes">服饰</Radio.Button>
                            </Radio.Group>
                        </Form.Item>
                    </> : <Form.Item name="purchaseGuidanceExcel" label="价格参考Excel"
                                     valuePropName="fileList" getValueFromEvent={(e: any) => e?.fileList}
                                     rules={[{required: true, message: '请上传Excel'}]}
                                     extra={<ExcelFieldHint requiredFields={['货号', '尺码']}
                                         note="只查询行情，不会创建真实出价；展示7/30/90天成交情况，缺失数据会显示暂无数据。"/>}>
                        <Upload accept=".xlsx,.xls" maxCount={1} beforeUpload={() => false}>
                            <Button icon={<UploadOutlined/>}>选择 Excel</Button>
                        </Upload>
                    </Form.Item>}
                </Form.Item>
            </>;
        }

        if (createPlatform === 'stockx' && (createTaskType === 'price_down' || createTaskType === 'lightning_price_down')) {
            const isLightning = createTaskType === 'lightning_price_down';
            return <>
                <Form.Item name="inventoryType" label="库存类型" initialValue="STANDARD">
                    <Radio.Group>
                        <Radio.Button value="STANDARD">现货</Radio.Button>
                        <Radio.Button value="CUSTODIAL">寄存</Radio.Button>
                    </Radio.Group>
                </Form.Item>
                {isLightning && (
                    <>
                        <Form.Item name="lightningDiffThreshold" label="闪电差价阈值" initialValue={50}
                                   extra="闪电价 - minprice ≤ 阈值时按 minprice 压价，否则按闪电价压价">
                            <InputNumber min={0} precision={0} style={{width: 140}} addonAfter="元"/>
                        </Form.Item>
                        <Form.Item name="noLightningAction" label="无闪电价操作" initialValue="delist"
                                   extra="得物连 minprice 都没有时统一直接下架">
                            <Radio.Group>
                                <Radio.Button value="delist">下架</Radio.Button>
                                <Radio.Button value="add_100">minprice + 100元</Radio.Button>
                            </Radio.Group>
                        </Form.Item>
                    </>
                )}
                <Form.Item name="excelFile" label="压价Excel" valuePropName="fileList"
                           getValueFromEvent={(e: any) => e?.fileList}
                           extra={isLightning ? <ExcelFieldHint
                               requiredFields={['货号', '尺码']}
                               optionalFields={['最低价($)']}
                               note="可选上传；最低价($)作为美元保底价保护线（填 -1 表示跳过），无需填写压价类型。"
                           /> : <ExcelFieldHint
                               requiredFields={['货号', '尺码']}
                               optionalFields={['最低价($)', '压价类型']}
                               note="压价类型留空即“默认”，还可填写“得物”或“得物3.5”。"
                           />}>
                    <Upload accept=".xlsx,.xls" maxCount={1} beforeUpload={() => false}>
                        <Button icon={<UploadOutlined/>}>选择文件</Button>
                    </Upload>
                </Form.Item>
                {/* 已按产品要求移除默认/得物费率说明块，相关信息保留在字段提示中。 */}
                <Form.Item name="interval" label="轮询间隔" initialValue={1800}>
                    <InputNumber min={10} style={{width: 120}} addonAfter="秒"/>
                </Form.Item>
                <Form.Item noStyle shouldUpdate={(prev, cur) => prev.excelFile !== cur.excelFile}>
                    {({getFieldValue}) => getFieldValue('excelFile')?.length > 0 && (
                        <Form.Item name="listingFetchMode" label="商品获取方式" initialValue="all"
                                   extra="按Excel货号搜索会逐个查询Excel中的货号，适合账号在售商品很多、Excel商品较少的场景">
                            <Radio.Group>
                                <Radio.Button value="all">全量扫描</Radio.Button>
                                <Radio.Button value="excel_search">按Excel货号搜索</Radio.Button>
                            </Radio.Group>
                        </Form.Item>
                    )}
                </Form.Item>
                <Form.Item noStyle shouldUpdate={(prev, cur) => prev.excelFile !== cur.excelFile || prev.listingFetchMode !== cur.listingFetchMode}>
                    {({getFieldValue}) => getFieldValue('excelFile')?.length > 0 && (
                        getFieldValue('listingFetchMode') !== 'excel_search' && (
                            <Form.Item name="processOutsideExcel" label="Excel外商品" valuePropName="checked" initialValue={false}>
                                <Switch checkedChildren="处理" unCheckedChildren="跳过"/>
                            </Form.Item>
                        )
                    )}
                </Form.Item>
                <Form.Item name="unprofitableAction" label="不盈利操作" initialValue="markup"
                           extra={isLightning ? '当按闪电规则算出的得物成本价不满足最低利润时执行' : '作用于未上传Excel、Excel外商品，以及Excel中的“得物/得物3.5”类型'}>
                    <Radio.Group>
                        <Radio.Button value="markup">加价$100</Radio.Button>
                        <Radio.Button value="delist">下架</Radio.Button>
                    </Radio.Group>
                </Form.Item>
            </>;
        }

        if (createPlatform === 'stockx' && createTaskType === 'fetch_listings') {
            return <>
                <Form.Item name="inventoryType" label="库存类型" initialValue="STANDARD">
                    <Radio.Group>
                        <Radio.Button value="STANDARD">现货</Radio.Button>
                        <Radio.Button value="CUSTODIAL">寄存</Radio.Button>
                    </Radio.Group>
                </Form.Item>
            </>;
        }

        if (createPlatform === 'stockx' && createTaskType === 'excel_delist') {
            return <>
                <Form.Item name="delistMode" label="下架类型" initialValue="excel">
                    <Radio.Group>
                        <Radio.Button value="excel">Excel下架</Radio.Button>
                        <Radio.Button value="all">全量下架</Radio.Button>
                    </Radio.Group>
                </Form.Item>
                <Form.Item name="inventoryType" label="库存类型" initialValue="STANDARD">
                    <Radio.Group>
                        <Radio.Button value="STANDARD">现货</Radio.Button>
                        <Radio.Button value="CUSTODIAL">寄存</Radio.Button>
                    </Radio.Group>
                </Form.Item>
                <Form.Item noStyle shouldUpdate={(prev, cur) => prev.delistMode !== cur.delistMode}>
                    {({getFieldValue}) => getFieldValue('delistMode') !== 'all' ? (
                        <Form.Item name="delistExcelFile" label="下架Excel" valuePropName="fileList"
                                   getValueFromEvent={(e: any) => e?.fileList} rules={[{required: true, message: '请上传Excel'}]}
                                   extra={<ExcelFieldHint
                                       requirement="填写「listingId」，或同时填写「货号」和「尺码」"
                                       note="按货号尺码时会搜索当前挂单，同尺码有多条将全部下架。"
                                   />}>
                            <Upload accept=".xlsx,.xls" maxCount={1} beforeUpload={() => false}>
                                <Button icon={<UploadOutlined/>}>选择文件</Button>
                            </Upload>
                        </Form.Item>
                    ) : (
                        <Form.Item wrapperCol={{offset: 6, span: 18}}>
                            <Alert type="warning" showIcon message="无需上传Excel，将下架所选库存类型下的全部挂单。创建前会再次确认。"/>
                        </Form.Item>
                    )}
                </Form.Item>
            </>;
        }

        if (createPlatform === 'stockx' && createTaskType === 'fetch_orders') {
            return <>
                <Form.Item name="orderTypes" label="订单类型" initialValue={['pending']}
                           rules={[{required: true, message: '请至少选择一种订单类型'}]}
                           extra="可同时获取多种类型，结果会合并到同一个任务明细中">
                    <Select mode="multiple" options={STOCKX_ORDER_TYPE_OPTIONS} placeholder="选择订单类型"/>
                </Form.Item>
            </>;
        }

        if (createPlatform === 'stockx' && createTaskType === 'update_custodial_prices') {
            return <Form.Item name="custodialPriceExcel" label="寄存改价Excel" valuePropName="fileList"
                              getValueFromEvent={(e: any) => e?.fileList}
                              rules={[{required: true, message: '请上传寄存改价Excel'}]}
                              extra={<ExcelFieldHint requiredFields={['listingId', '价格']}
                                  note="使用寄存商品导出表，新增“价格”列填写目标售价（正整数美元）；其他列不参与匹配。只执行一次，先停止同账号寄存压价。支持.xls/.xlsx，最大10MB。"/>}>
                <Upload accept=".xlsx,.xls" maxCount={1} beforeUpload={() => false}>
                    <Button icon={<UploadOutlined/>}>选择文件</Button>
                </Upload>
            </Form.Item>;
        }

        if (createPlatform === 'stockx' && createTaskType === 'fetch_shipments') {
            return <Form.Item name="shipmentTypes" label="货运类型" initialValue={['packed']}
                              rules={[{required: true, message: '请至少选择一种货运类型'}]}
                              extra="每件商品一行，附带货运号和追踪号码；可同时获取多种类型">
                <Select mode="multiple" options={STOCKX_SHIPMENT_TYPE_OPTIONS} placeholder="选择货运类型"/>
            </Form.Item>;
        }

        if (createPlatform === 'stockx' && createTaskType === 'purchase') {
            return <>
                <Form.Item name="purchaseOperation" label="操作" initialValue="bids"
                           rules={[{required: true, message: '请选择购买操作'}]}>
                    <Radio.Group>
                        {STOCKX_PURCHASE_OPERATION_OPTIONS.map(option => (
                            <Radio.Button key={option.value} value={option.value}>{option.label}</Radio.Button>
                        ))}
                    </Radio.Group>
                </Form.Item>
                <Form.Item noStyle shouldUpdate={(prev, cur) =>
                    prev.purchaseOperation !== cur.purchaseOperation || prev.deleteBidsMode !== cur.deleteBidsMode}>
                    {({getFieldValue}) => getFieldValue('purchaseOperation') === 'create_bids' ? <>
                        <Form.Item name="createBidsExcelFile" label="出价Excel" valuePropName="fileList"
                                   getValueFromEvent={(e: any) => e?.fileList}
                                   rules={[{required: true, message: '请上传创建出价Excel'}]}
                                   extra={<ExcelFieldHint
                                       requirement="填写「货号」「尺码」「价格」三列；可选「variantId」列"
                                       note="价格为整数美元；尺码支持 US M、US W、EU 前缀及 S/M/XL 等服饰尺码。填写 variantId 时按 variantId 精确出价，尺码可留空（可直接使用购买价格参考导出的 variantId）。任务会跳过已有有效出价。"
                                   />}>
                            <Upload accept=".xlsx,.xls" maxCount={1} beforeUpload={() => false}>
                                <Button icon={<UploadOutlined/>}>选择文件</Button>
                            </Upload>
                        </Form.Item>
                        <BidFeeMonitorFields/>
                    </> : getFieldValue('purchaseOperation') === 'update_bids' ? <>
                        <Form.Item name="updateBidsExcelFile" label="修改出价Excel" valuePropName="fileList"
                                   getValueFromEvent={(e: any) => e?.fileList}
                                   rules={[{required: true, message: '请上传修改出价Excel'}]}
                                   extra={<ExcelFieldHint
                                       requirement="填写「出价ID」「价格」；开启费率监控时还需填写「费率配置是否启用」"
                                       note="行级填写“是”才执行盈利判断；填写“否”保持原有最高价追价逻辑。"
                                   />}>
                            <Upload accept=".xlsx,.xls" maxCount={1} beforeUpload={() => false}>
                                <Button icon={<UploadOutlined/>}>选择文件</Button>
                            </Upload>
                        </Form.Item>
                        <Form.Item name="updateBidsInterval" label="轮询间隔" initialValue={300}
                                   rules={[{required: true, message: '请输入轮询间隔'}]}
                                   extra="每轮重新读取当前出价和市场最高出价；建议5分钟，最短60秒。">
                            <InputNumber min={60} max={86400} addonAfter="秒" style={{width: 220}}/>
                        </Form.Item>
                        <BidFeeMonitorFields includeOutsideExcel/>
                    </> : getFieldValue('purchaseOperation') === 'delete_bids' ? <>
                        <Form.Item name="deleteBidsMode" label="撤销范围" initialValue="all">
                            <Radio.Group>
                                <Radio.Button value="all">全部撤销</Radio.Button>
                                <Radio.Button value="style_ids">指定货号</Radio.Button>
                            </Radio.Group>
                        </Form.Item>
                        {getFieldValue('deleteBidsMode') === 'style_ids' ? (
                            <Form.Item name="deleteBidsExcelFile" label="货号Excel"
                                       valuePropName="fileList" getValueFromEvent={(e: any) => e?.fileList}
                                       rules={[{required: true, message: '请上传待撤销货号Excel'}]}
                                       extra={<ExcelFieldHint
                                           requiredFields={['货号']}
                                           note="只按货号精确匹配；同一货号下所有尺码的当前有效出价都会撤销。"
                                       />}>
                                <Upload accept=".xlsx,.xls" maxCount={1} beforeUpload={() => false}>
                                    <Button icon={<UploadOutlined/>}>选择文件</Button>
                                </Upload>
                            </Form.Item>
                        ) : (
                            <Form.Item wrapperCol={{offset: 6, span: 18}}>
                                <Alert type="warning" showIcon
                                       message="无需上传Excel，将撤销所选账号当前的全部有效出价。创建前会再次确认。"/>
                            </Form.Item>
                        )}
                    </> : null}
                </Form.Item>
            </>;
        }

        if (createPlatform === 'stockx' && createTaskType === 'replenishment') {
            return <>
                <Form.Item name="soldTimeRange" label="售出时间" initialValue={[moment().subtract(12, 'hours'), moment()]}
                           rules={[{required: true, message: '请选择售出时间范围'}]}
                           extra="仅查询待处理订单，每笔售出独立补回 1 件">
                    <DatePicker.RangePicker
                        showTime={{format: 'HH:mm'}}
                        format="YYYY-MM-DD HH:mm"
                        separator="至"
                        allowClear={false}
                        placeholder={['开始时间', '结束时间']}
                        style={{width: '100%'}}
                    />
                </Form.Item>
            </>;
        }

        return <div style={{color: '#999', padding: '8px 0', textAlign: 'center'}}>
            该任务类型无需额外配置，直接点击创建即可
        </div>;
    };

    // ==================== 参数 Modal ====================

    const PARAM_LABELS: Record<string, string> = {
        inventoryType: '库存类型', keywords: '关键词', sorts: '排序方式',
        pageCount: '查询页数', searchType: '搜索类型', interval: '执行间隔',
        maxListCount: '最大上架数', searchMode: '搜索方式', operation: '操作', inputCount: '输入行数', modelNoCount: '货号数', modelNoSearch: '货号搜索模式', modelNoSizeFilters: '指定尺码', listingFetchMode: '商品获取方式', processOutsideExcel: '处理Excel外商品', feeMonitorEnabled: '费率监控', merchantFeeRate: '手续费', minMerchantFee: '最低手续费', transferFeeRate: '转账费', unprofitableAction: '不盈利操作', lightningDiffThreshold: '闪电差价阈值', noLightningAction: '无闪电价操作', delistMode: '下架类型', deleteMode: '撤销范围',
        orderTypes: '订单类型', shipmentTypes: '货运类型', soldStartTime: '售出开始时间', soldEndTime: '售出结束时间',
        region: '发货区域', marketplaceId: '站点', currency: '币种', merchantLocationKey: '发货地点', fulfillmentPolicyId: '物流政策',
        trigger: '触发方式', priceFormula: '上架价格公式', quantity: '每尺码数量', intervalHours: '自动间隔', priceMultiplier: '得物价格系数', priceAddition: '固定加价', defaultProfit: '默认目标盈利', freight: '运费', overrideCount: '单独设置货号数', agFreights: 'AG运费(≤35/≤39.5/≤44/≤47.5/其余)', nonAgFreights: '非AG运费(≤35/≤39.5/≤44/≤47.5/其余)', profitThreshold: '得物价阈值', profitLow: '≤阈值目标盈利', profitHigh: '>阈值目标盈利', adRateAdjust: '广告费率调整', leadMinSkuCount: '引流最少SKU数', leadProfit: '引流目标盈利', discountPercent: '活动折扣', sellerSharePercent: '卖家承担比例', sellerSubsidyRate: '卖家承担补贴率', ruleCount: '表格行数', scope: '刊登范围', viewDays: '浏览人数天数',
    };

    const formatParamValue = (k: string, v: any): string => {
        if (k === 'inventoryType') return v === 'STANDARD' ? '现货' : '寄存';
        if (k === 'operation') {
            const labels: Record<string, string> = {
                fetch_price: '获取最低价',
                create_listing: '按指定价格上架',
                create_listing_by_model: '按货号尺码上架',
                bids: '获取出价',
                orders: '获取订单',
                history: '获取历史记录',
                create_bids: '创建出价',
                update_bids: '修改出价',
                delete_bids: '撤销出价',
            };
            return labels[v] || String(v);
        }
        if (k === 'region') return v === 'us' ? '美区' : '港区';
        if (k === 'scope') return v === 'ended' ? '已结束' : v === 'all' ? '全部' : '在售';
        if (k === 'viewDays') return `最近${v}天`;
        if (k === 'delistMode') return v === 'all' ? '全量下架' : 'Excel下架';
        if (k === 'deleteMode') return v === 'style_ids' ? '指定货号' : '全部撤销';
        if (k === 'inputCount') return `${v}行`;
        if (k === 'modelNoCount') return `${v}个`;
        if (k === 'feeMonitorEnabled') return v ? '开启' : '关闭';
        if (k === 'merchantFeeRate' || k === 'transferFeeRate') return formatRatePercent(v);
        if (k === 'minMerchantFee') return `$${v}`;
        if (k === 'processOutsideExcel') return v ? '是' : '否';
        if (k === 'listingFetchMode') return v === 'excel_search' ? '按Excel货号搜索' : '全量扫描';
        if (k === 'searchType') return v === 'shoes' ? '鞋类' : '服饰';
        if (k === 'unprofitableAction') return v === 'markup' ? '加价$100' : '下架';
        if (k === 'lightningDiffThreshold') return `¥${v}`;
        if (k === 'noLightningAction') return v === 'add_100' ? 'minprice + 100元' : '下架';
        if (k === 'trigger') return v === 'scheduled' ? '自动触发' : '手动触发';
        if (k === 'intervalHours') return `${v}小时`;
        if (k === 'priceAddition' || k === 'defaultProfit' || k === 'freight' || k === 'profitThreshold'
            || k === 'profitLow' || k === 'profitHigh' || k === 'leadProfit') return `¥${v}`;
        if (k === 'agFreights' || k === 'nonAgFreights') return (Array.isArray(v) ? v : [v]).map((f: any) => `¥${f}`).join(' / ');
        if (k === 'adRateAdjust') return `${Number(v) > 0 ? '+' : ''}${v}个百分点`;
        if (k === 'leadMinSkuCount') return `${v}个`;
        if (k === 'discountPercent' || k === 'sellerSharePercent') return `${v}%`;
        if (k === 'sellerSubsidyRate') return `标价的${Number((Number(v) * 100).toFixed(4))}%`;
        if (k === 'ruleCount') return `${v}行`;
        if (k === 'overrideCount') return `${v}个`;
        if (k === 'orderTypes') {
            const labels: Record<string, string> = {pending: '待处理', completed: '已完成', cancelled: '已取消', pending_payout: '待付款'};
            const values = Array.isArray(v) ? v : String(v).split(',');
            return values.map((value: string) => labels[value] || value).join(', ');
        }
        if (k === 'shipmentTypes') {
            const values = Array.isArray(v) ? v : String(v).split(',');
            return values.map((value: string) =>
                STOCKX_SHIPMENT_TYPE_OPTIONS.find(option => option.value === value)?.label || value).join(', ');
        }
        if (k === 'maxListCount') return v && v > 0 ? `${v}条` : '不限';
        if (k === 'interval') return `${v}秒`;
        if (k === 'sorts') return String(v).split(',').join(', ');
        if (k === 'keywords') return String(v).split('\n').join(', ');
        if (k === 'searchMode') return v === 'model_no' ? '货号搜索' : '关键字搜索';
        if (k === 'modelNoSizeFilters' && v && typeof v === 'object') {
            return Object.entries(v)
                .map(([modelNo, sizes]) => `${modelNo}: ${(sizes as string[]).join(', ')}`)
                .join('; ');
        }
        return String(v);
    };

    // ==================== 渲染 ====================

    return <>
        <Card title="StockX 压价通道观测" size="small" style={{marginBottom: 16}}>
            <Alert type="info" showIcon style={{marginBottom: 12}}
                   message="以下按 Bulk、Single、HTTP 403、BlockScript 和网络无响应分别统计。双通道429进入3小时限流冷却；HTTP 403/BlockScript进入独立15分钟拦截冷却；本地1 QPS忙只切号或排队。"/>
            <Table columns={rateColumns} dataSource={stockxRateStatus} rowKey="accountName"
                   size="small" pagination={false} scroll={{x: 2200}}/>
        </Card>
        <div style={{display: 'flex', justifyContent: 'space-between', alignItems: 'flex-start', marginBottom: 16}}>
            <Form form={conditionForm} layout="inline" style={{flex: 1, flexWrap: 'wrap', gap: 8}}>
                <Form.Item name="platform" label="平台">
                    <Select style={{width: 120}} placeholder="全部" allowClear
                        options={[{label: 'KickScrew', value: 'kickscrew'}, {label: 'StockX', value: 'stockx'}, {label: 'eBay', value: 'ebay'}]}/>
                </Form.Item>
                <Form.Item name="taskType" label="类型">
                    <Select style={{width: 130}} placeholder="全部" allowClear
                        options={ALL_TASK_OPTIONS}/>
                </Form.Item>
                <Form.Item name="status" label="状态">
                    <Select style={{width: 110}} placeholder="全部" allowClear
                        options={[
                            {label: '运行中', value: 'running'}, {label: '成功', value: 'success'},
                            {label: '失败', value: 'failed'}, {label: '已取消', value: 'cancel'},
                            {label: '已暂停', value: 'paused'},
                        ]}/>
                </Form.Item>
                <Form.Item>
                    <Space>
                        <Button type="primary" onClick={queryTaskList}>查询</Button>
                        <Button onClick={() => { conditionForm.resetFields(); queryTaskList(); }}>重置</Button>
                    </Space>
                </Form.Item>
            </Form>
            <Button type="primary" icon={<PlusOutlined/>} onClick={openCreateModal}>
                新建任务
            </Button>
        </div>

        <Table
            columns={columns} dataSource={taskList} rowKey="id" size="middle"
            pagination={{
                current: pageIndex, pageSize, total, showSizeChanger: true, showTotal: t => `共 ${t} 条`,
                onChange: (c, s) => { setPageIndex(c); setPageSize(s); }
            }}
        />

        {/* 新建任务 Modal */}
        <Modal
            title="新建任务" open={createModalVisible} width={560}
            onCancel={() => setCreateModalVisible(false)}
            onOk={handleCreateTask} confirmLoading={creating}
            okText="创建任务" cancelText="取消"
        >
            <Form form={createForm} layout="horizontal" labelAlign="right" labelWrap
                  labelCol={{span: 6}} wrapperCol={{span: 18}}
                  onValuesChange={() => { createFormDirtyRef.current = true; }}
                  style={{width: '100%', maxWidth: 440, margin: '20px auto 0'}}>
                <Form.Item label="平台">
                    <Select value={createPlatform} onChange={(v) => {
                        setCreatePlatform(v);
                        setCreateTaskType(v === 'ebay' ? 'ebay_bulk_listing' : 'price_down');
                        createForm.resetFields();
                    }} style={{width: 320}}>
                        <Select.Option value="stockx">StockX</Select.Option>
                        <Select.Option value="kickscrew">KickScrew</Select.Option>
                        <Select.Option value="ebay">eBay</Select.Option>
                    </Select>
                </Form.Item>
                {createPlatform === 'stockx' && (
                    <Form.Item name="accountId" label="账号" rules={[{required: true, message: '请选择账号'}]}>
                        <Select placeholder="选择账号" style={{width: 320}}
                                options={stockxAccounts.map((a: any) => ({label: a.name, value: a.name}))}/>
                    </Form.Item>
                )}
                <Form.Item label="任务类型">
                    <Select value={createTaskType} options={createPlatform === 'ebay' ? EBAY_TASK_OPTIONS : STOCKX_TASK_OPTIONS}
                            onChange={(v) => { setCreateTaskType(v); const acc = createForm.getFieldValue('accountId'); createForm.resetFields(); if (acc) createForm.setFieldValue('accountId', acc); }}
                            style={{width: 320}}/>
                </Form.Item>
                <Divider style={{margin: '8px 0 20px'}}/>
                {renderCreateForm()}
            </Form>
        </Modal>

        {/* 参数查看 Modal */}
        <Modal title="任务参数" open={paramsModalVisible} onCancel={() => setParamsModalVisible(false)} footer={null} width={480}>
            {paramsModalData && (
                <table style={{width: '100%', borderCollapse: 'collapse'}}>
                    <tbody>
                    {Object.entries(paramsModalData).filter(([key]) => key !== 'fetchPayout').map(([key, value]) => (
                        <tr key={key} style={{borderBottom: '1px solid #f0f0f0'}}>
                            <td style={{padding: '10px 12px', color: '#666', width: 140, fontWeight: 500}}>
                                {PARAM_LABELS[key] || key}
                            </td>
                            <td style={{padding: '10px 12px'}}>{formatParamValue(key, value)}</td>
                        </tr>
                    ))}
                    </tbody>
                </table>
            )}
        </Modal>

        {/* Excel预览 Modal */}
        <Modal title={previewTitle} open={previewVisible} onCancel={() => setPreviewVisible(false)} footer={null} width={600}>
            <Table dataSource={previewData} rowKey={(r, i) => `${r.listingId || r.styleId}:${r.size}:${i}`} size="small"
                pagination={{pageSize: 20, showTotal: (t: number) => `共 ${t} 条`}}
                columns={previewColumns}
            />
        </Modal>

        {/* 任务明细 Modal */}
        <TaskItemModal
            visible={taskItemModalVisible} taskId={selectedTaskId}
            onClose={() => { setTaskItemModalVisible(false); setSelectedTaskId(null); setSelectedTaskRecord(null); }}
            taskType={selectedTaskRecord?.taskType}
            params={selectedTaskRecord?.params}
            attributes={selectedTaskRecord?.attributes}
            round={selectedTaskRecord?.round}
            defaultAutoRefresh={selectedTaskRecord?.status === 'running' || selectedTaskRecord?.status === '运行中'}
        />
    </>
}

export default TaskPage;
