package cn.ken.shoes.model.entity;

import com.alibaba.excel.annotation.ExcelIgnore;
import com.alibaba.excel.annotation.ExcelProperty;
import com.alibaba.fastjson.annotation.JSONField;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

import java.util.Date;

@Data
@TableName("poison_price")
public class PoisonPriceDO {

    @TableId(type = IdType.AUTO)
    private Long id;

    @ExcelProperty("货号")
    private String modelNo;

    @ExcelProperty("EU码")
    private String euSize;

    @ExcelProperty("价格")
    private Integer price;

    @ExcelProperty("普通发货价格")
    private Integer normalPrice;

    @ExcelProperty("闪电直发价格")
    private Integer lightningPrice;

    @ExcelProperty("更新时间")
    private Date updateTime;

    /**
     * 标记当前缓存对象已走过支持渠道拆分（普通发货/闪电直发）的价格源解析，
     * 用于区分启动时从数据库导入的历史旧记录或仅含最低价的无渠道回退源记录。
     */
    @ExcelIgnore
    @TableField(exist = false)
    @JsonIgnore
    @JSONField(serialize = false, deserialize = false)
    @EqualsAndHashCode.Exclude
    @ToString.Exclude
    private boolean channelResolved;

}
