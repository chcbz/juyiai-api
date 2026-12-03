package cn.jia.wx.mapper;

import cn.jia.wx.entity.MpInfoEntity;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;

/**
 * <p>
 *  Mapper 接口
 * </p>
 *
 * @author chc
 * @since 2021-01-09
 */
public interface MpInfoMapper extends BaseMapper<MpInfoEntity> {

    @org.apache.ibatis.annotations.Select("SELECT secret FROM wx_mp_info WHERE BINARY appid = BINARY #{appId} AND status=1")
    String activeMiniProgramSecret(@org.apache.ibatis.annotations.Param("appId") String appId);
}
