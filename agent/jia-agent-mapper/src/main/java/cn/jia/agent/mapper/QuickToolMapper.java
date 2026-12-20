package cn.jia.agent.mapper;

import org.apache.ibatis.annotations.*;
import java.util.List;

public interface QuickToolMapper {
    record Owner(String tenant,String client,String owner) {}
    record Item(String code,String title) {}
    record Draft(String code,long revision,String document,boolean published,boolean listed) {}
    String OWN="tenant_id=#{s.tenant} AND client_id=#{s.client} AND owner_jiacn=#{s.owner}";
    String CURRENT="SELECT code,revision,CAST(draft_json AS CHAR) AS document,(published_json IS NOT NULL) AS published,listed FROM agent_quick_tool WHERE "+OWN;
    @Select("SELECT code,JSON_UNQUOTE(JSON_EXTRACT(published_json,'$.title')) AS title FROM agent_quick_tool WHERE listed=true AND published_json IS NOT NULL ORDER BY changed_at DESC,code LIMIT 100") List<Item> catalog();
    record CatalogRow(String code,String title,long changedAt) {}
    @Select("""
        SELECT code,JSON_UNQUOTE(JSON_EXTRACT(published_json,'$.title')) AS title,changed_at AS changedAt
        FROM agent_quick_tool WHERE listed=true AND published_json IS NOT NULL
          AND (changed_at < #{stamp} OR (changed_at = #{stamp} AND code > #{after}))
        ORDER BY changed_at DESC,code LIMIT #{limit}
        """)
    List<CatalogRow> catalogPage(@Param("stamp") long stamp,@Param("after") String after,@Param("limit") int limit);
    @Select("SELECT CAST(published_json AS CHAR) FROM agent_quick_tool WHERE code=#{code} AND published_json IS NOT NULL") String published(@Param("code") String code);
    record Scheduled(String code,String document) {}
    String SCHEDULED="SELECT code,CAST(JSON_REMOVE(published_json,'$.files') AS CHAR) AS document FROM agent_quick_tool "
            + "WHERE tenant_id=#{s.tenant} AND client_id=#{s.client} AND (listed=true OR owner_jiacn=#{s.owner}) "
            + "AND JSON_EXTRACT(published_json,'$.schedulePersona') IS NOT NULL ";
    @Select(SCHEDULED+"AND JSON_UNQUOTE(JSON_EXTRACT(published_json,'$.schedulePersona'))=#{persona} ORDER BY changed_at DESC,code LIMIT 100")
    List<Scheduled> scheduled(@Param("s") Owner s,@Param("persona") String persona);
    @Select(SCHEDULED+"AND code=#{code}")
    Scheduled scheduledByCode(@Param("s") Owner s,@Param("code") String code);
    @Select(CURRENT+" ORDER BY changed_at DESC,code LIMIT 100") List<Draft> mine(@Param("s") Owner s);
    // Publication pins are runtime metadata, not author edits. Hidden tools have no live baseline.
    String CHANGED="(published_json IS NOT NULL AND draft_json != JSON_REMOVE(published_json,'$.publication')) AS changed";
    record AuthorDraft(long revision,String document,boolean published,boolean listed,boolean changed) {}
    @Select("SELECT revision,CAST(draft_json AS CHAR) AS document,(published_json IS NOT NULL) AS published,listed,"+CHANGED+" FROM agent_quick_tool WHERE "+OWN+" AND code=#{code}")
    AuthorDraft authorDraft(@Param("s") Owner s,@Param("code") String code);
    record IdeaRequest(String documentSha,String code) {}
    @Insert("INSERT INTO agent_quick_tool_idea_request(request_sha,document_sha,code) VALUES(#{key},#{sha},#{code}) ON DUPLICATE KEY UPDATE request_sha=request_sha")
    void reserveIdea(@Param("key") String key,@Param("sha") String sha,@Param("code") String code);
    @Select("SELECT document_sha AS documentSha,code FROM agent_quick_tool_idea_request WHERE request_sha=#{key} FOR UPDATE")
    IdeaRequest ideaRequest(@Param("key") String key);
    record Summary(String code,String title,boolean published,boolean listed,boolean changed,String operation,String description) {}
    @Select("SELECT code,JSON_UNQUOTE(JSON_EXTRACT(draft_json,'$.title')) AS title,(published_json IS NOT NULL) AS published,listed,"+CHANGED+
            ",JSON_UNQUOTE(JSON_EXTRACT(draft_json,'$.operation')) AS operation,JSON_UNQUOTE(JSON_EXTRACT(draft_json,'$.description')) AS description FROM agent_quick_tool WHERE "+OWN+" AND code>#{after} ORDER BY code LIMIT 51")
    List<Summary> summaries(@Param("s") Owner s,@Param("after") String after);
    @Select(CURRENT+" AND code=#{code}") Draft owned(@Param("s") Owner s,@Param("code") String code);
    @Select(CURRENT+" AND code=#{code} FOR SHARE") Draft lockOwnedDraft(@Param("s") Owner s,@Param("code") String code);
    @Insert("INSERT INTO agent_quick_tool(code,tenant_id,client_id,owner_jiacn,revision,draft_json,changed_at) VALUES(#{code},#{s.tenant},#{s.client},#{s.owner},1,#{doc},#{now})") int create(@Param("s") Owner s,@Param("code") String code,@Param("doc") String doc,@Param("now") long now);
    String CAS=" WHERE "+OWN+" AND code=#{code} AND revision=#{rev}";
    @Update("UPDATE agent_quick_tool SET draft_json=JSON_SET(draft_json,'$.title',#{title},'$.description',#{description}),revision=revision+1,changed_at=#{now}"+CAS)
    int editBasics(@Param("s") Owner owner,@Param("code") String code,@Param("rev") long revision,@Param("title") String title,@Param("description") String description,@Param("now") long now);
    @Update("UPDATE agent_quick_tool SET draft_json=#{doc},revision=revision+1,changed_at=#{now}"+CAS) int edit(@Param("s") Owner s,@Param("code") String code,@Param("rev") long rev,@Param("doc") String doc,@Param("now") long now);
    @Update("UPDATE agent_quick_tool SET published_json=draft_json,listed=#{list},revision=revision+1,changed_at=#{now}"+CAS) int publish(@Param("s") Owner s,@Param("code") String code,@Param("rev") long rev,@Param("list") boolean list,@Param("now") long now);
    @Update("UPDATE agent_quick_tool SET published_json=JSON_SET(draft_json,'$.publication',CAST(#{snapshot} AS JSON)),listed=#{list},revision=revision+1,changed_at=#{now}"+CAS) int publishTask(@Param("s") Owner s,@Param("code") String code,@Param("rev") long rev,@Param("list") boolean list,@Param("snapshot") String snapshot,@Param("now") long now);
    @Update("UPDATE agent_quick_tool SET published_json=NULL,listed=false,revision=revision+1,changed_at=#{now}"+CAS) int withdraw(@Param("s") Owner s,@Param("code") String code,@Param("rev") long rev,@Param("now") long now);
    @Delete("DELETE FROM agent_quick_tool"+CAS+" AND published_json IS NULL")
    int deleteUnpublished(@Param("s") Owner owner,@Param("code") String code,@Param("rev") long revision);
}
