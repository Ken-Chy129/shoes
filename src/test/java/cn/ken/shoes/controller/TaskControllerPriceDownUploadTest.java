package cn.ken.shoes.controller;

import cn.ken.shoes.ShoesContext;
import cn.ken.shoes.common.LightningPricePolicy;
import cn.ken.shoes.common.ListingFetchMode;
import cn.ken.shoes.common.PriceDownType;
import cn.ken.shoes.common.Result;
import cn.ken.shoes.config.StockXConfig;
import cn.ken.shoes.config.TaskSwitch;
import cn.ken.shoes.manager.ConfigManager;
import cn.ken.shoes.manager.TaskInputSnapshotStore;
import cn.ken.shoes.model.stockx.StockXAccount;
import cn.ken.shoes.model.excel.StockXPriceDownInputExcel;
import com.alibaba.excel.EasyExcel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockMultipartFile;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TaskControllerPriceDownUploadTest {

    private static final String ACCOUNT_ID = "running-upload-account";
    private static final String INVENTORY_TYPE = "STANDARD";

    @TempDir
    Path tempDir;

    @AfterEach
    void cleanUp() {
        ShoesContext.getPriceDownMap(ACCOUNT_ID, INVENTORY_TYPE).clear();
        TaskSwitch.clearExcelState(ACCOUNT_ID, INVENTORY_TYPE);
        StockXConfig.setAccounts(List.of());
    }

    @Test
    void uploadCanPrepareTheNextExcelTaskWhileFullScanIsRunning() throws Exception {
        StockXAccount account = new StockXAccount();
        account.setName(ACCOUNT_ID);
        StockXConfig.setAccounts(List.of(account));
        Map<String, ShoesContext.PriceDownConfig> runningInput = Map.of(
                "RUNNING:42", new ShoesContext.PriceDownConfig(100, false));
        TaskSwitch.setPriceDownInput(ACCOUNT_ID, INVENTORY_TYPE, ListingFetchMode.ALL, runningInput);
        TaskSwitch.setExcelRunning(ACCOUNT_ID, INVENTORY_TYPE, ListingFetchMode.ALL, true);

        TaskController controller = new TaskController();
        setField(controller, "configManager", new ConfigManager() {
            @Override
            public void savePriceDownExcel(String accountId, String inventoryType) {
                // no-op: this test only verifies upload/runtime isolation
            }
        });
        StockXPriceDownInputExcel row = new StockXPriceDownInputExcel();
        row.setStyleId("NEXT");
        row.setSize("43");
        row.setMinPrice(120);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        EasyExcel.write(output, StockXPriceDownInputExcel.class).sheet().doWrite(List.of(row));
        MockMultipartFile file = new MockMultipartFile(
                "file", "pricedown.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                output.toByteArray());

        Result<Integer> result = controller.uploadPriceDownExcel(file, ACCOUNT_ID, INVENTORY_TYPE);

        assertThat(result.getSuccess()).isTrue();
        assertThat(result.getData()).isEqualTo(1);
        assertThat(ShoesContext.getPriceDownMap(ACCOUNT_ID, INVENTORY_TYPE))
                .containsOnlyKeys("NEXT:43");
        assertThat(TaskSwitch.getPriceDownInput(
                ACCOUNT_ID, INVENTORY_TYPE, ListingFetchMode.ALL))
                .containsOnlyKeys("RUNNING:42");
    }

    @Test
    void rejectsConflictingCrossTypeUploadWithoutOverwritingGlobalPriceDownMap() throws Exception {
        StockXAccount account = new StockXAccount();
        account.setName(ACCOUNT_ID);
        StockXConfig.setAccounts(List.of(account));
        ShoesContext.getPriceDownMap(ACCOUNT_ID, INVENTORY_TYPE).put(
                "EXISTING:42", new ShoesContext.PriceDownConfig(110, false));
        TaskSwitch.tryStartExcel(ACCOUNT_ID, INVENTORY_TYPE, ListingFetchMode.ALL, null);

        TaskController controller = new TaskController();
        setField(controller, "configManager", new ConfigManager() {
            @Override
            public void savePriceDownExcel(String accountId, String inventoryType) {
                throw new AssertionError("冲突上传不应落盘覆盖已有Excel");
            }
        });
        StockXPriceDownInputExcel row = new StockXPriceDownInputExcel();
        row.setStyleId("CONFLICT");
        row.setSize("43");
        row.setMinPrice(120);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        EasyExcel.write(output, StockXPriceDownInputExcel.class).sheet().doWrite(List.of(row));
        MockMultipartFile file = new MockMultipartFile(
                "file", "lightning.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                output.toByteArray());

        Result<Integer> rejected = controller.uploadPriceDownExcel(
                file, ACCOUNT_ID, INVENTORY_TYPE, "lightning_price_down", "all");

        assertThat(rejected.getSuccess()).isFalse();
        assertThat(ShoesContext.getPriceDownMap(ACCOUNT_ID, INVENTORY_TYPE))
                .containsOnlyKeys("EXISTING:42");
    }

    @Test
    void readsTaskSpecificPriceDownSnapshotBeforeFallingBackToGlobalContext() throws Exception {
        ShoesContext.getPriceDownMap(ACCOUNT_ID, INVENTORY_TYPE).put(
                "GLOBAL:40", new ShoesContext.PriceDownConfig(99, false, PriceDownType.POISON));
        TaskInputSnapshotStore store = new TaskInputSnapshotStore(tempDir.resolve("snapshots"));
        store.savePriceDown(77L, Map.of(
                "SNAPSHOT:42.5", new ShoesContext.PriceDownConfig(155, false, PriceDownType.DEFAULT)));

        TaskController controller = new TaskController();
        setField(controller, "taskInputSnapshotStore", store);

        Result<List<Map<String, Object>>> snapshotRes =
                controller.getPriceDownExcelData(77L, ACCOUNT_ID, INVENTORY_TYPE);
        assertThat(snapshotRes.getSuccess()).isTrue();
        assertThat(snapshotRes.getData()).singleElement().satisfies(row -> {
            assertThat(row.get("styleId")).isEqualTo("SNAPSHOT");
            assertThat(row.get("size")).isEqualTo("42.5");
            assertThat(row.get("minPrice")).isEqualTo(155);
        });
    }

    private static void setField(Object target, String fieldName, Object value) throws Exception {
        Field field = TaskController.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }
}
