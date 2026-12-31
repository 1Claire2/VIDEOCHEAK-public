package com.videocheak.user;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

@Service
public class AuditService {
    private final AuditMapper mapper;private final ObjectMapper json;
    public AuditService(AuditMapper mapper,ObjectMapper json){this.mapper=mapper;this.json=json;}
    public Map<String,Object> page(int page,int size,String actorId,String targetId,String action,String result,String from,String to){
        if(page<1||page>10000||size<1||size>100)throw Fields.bad();
        Instant end=Instant.now(),start=end.minusSeconds(7*86400L);
        if((from==null)!=(to==null))throw Fields.bad();
        if(from!=null){try{start=OffsetDateTime.parse(from).toInstant();end=OffsetDateTime.parse(to).toInstant();}catch(Exception e){throw Fields.bad();}if(!start.isBefore(end)||end.isAfter(start.plusSeconds(31*86400L)))throw Fields.bad();}
        Long actor=actorId==null?null:Fields.id(actorId),target=targetId==null?null:Fields.id(targetId);
        if(action!=null&&!List.of("USER_REGISTERED","LOGIN","LOGOUT","PROFILE_UPDATED","PASSWORD_CHANGED","USER_CREATED","USER_ROLE_CHANGED","USER_STATUS_CHANGED","RESET_TICKET_ISSUED","PASSWORD_RESET","ADMIN_BOOTSTRAPPED").contains(action))throw Fields.bad();
        if(result!=null&&!List.of("SUCCESS","FAILURE","NO_CHANGE").contains(result))throw Fields.bad();
        long total=mapper.count(start,end,actor,target,action,result);
        var items=mapper.page(start,end,actor,target,action,result,size,(page-1)*size).stream().map(this::view).toList();
        return Map.of("items",items,"page",page,"pageSize",size,"total",total);
    }
    private Map<String,Object> view(AuditMapper.AuditRow row){
        Map<String,Object> out=new LinkedHashMap<>();out.put("id",String.valueOf(row.id));out.put("actorUserId",row.actorUserId==null?null:String.valueOf(row.actorUserId));out.put("targetUserId",row.targetUserId==null?null:String.valueOf(row.targetUserId));out.put("action",row.action);out.put("result",row.result);out.put("reasonCode",row.reasonCode);out.put("changeReason",row.changeReason);
        try{out.put("changes",json.readValue(row.changesJson,Map.class));}catch(JsonProcessingException e){throw new IllegalStateException("Invalid audit JSON",e);}
        out.put("requestId",row.requestId);out.put("occurredAt",row.occurredAt);return out;
    }
}
