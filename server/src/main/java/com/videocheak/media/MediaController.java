package com.videocheak.media;

import com.videocheak.common.Api;
import com.videocheak.common.RequestIdFilter;
import com.videocheak.security.CurrentUser;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/videos")
public class MediaController {
    private final MediaService media;private final CurrentUser current;
    public MediaController(MediaService media,CurrentUser current){this.media=media;this.current=current;}
    private long owner(){var user=current.require();if(!user.role().equals("UPLOADER"))throw Api.forbidden("ACCESS_DENIED","没有上传者权限");return user.id();}
    private Api.Body ok(Object data,HttpServletRequest req){return Api.ok(data,RequestIdFilter.id(req));}
    @PostMapping("/uploads") public ResponseEntity<Api.Body> start(@RequestBody MediaService.Start body,HttpServletRequest req){var result=media.start(owner(),body);return ResponseEntity.status(result.created()?201:200).body(ok(result.view(),req));}
    @PostMapping("/uploads/{id}/parts/{number}/url") public Api.Body url(@PathVariable String id,@PathVariable int number,HttpServletRequest req){return ok(media.partUrl(owner(),id,number),req);}
    @GetMapping("/uploads/{id}") public Api.Body upload(@PathVariable String id,HttpServletRequest req){return ok(media.upload(owner(),id),req);}
    @PostMapping("/uploads/{id}/complete") public ResponseEntity<Api.Body> complete(@PathVariable String id,HttpServletRequest req){return ResponseEntity.accepted().body(ok(media.complete(owner(),id),req));}
    @DeleteMapping("/uploads/{id}") public ResponseEntity<Api.Body> cancel(@PathVariable String id,HttpServletRequest req){return ResponseEntity.accepted().body(ok(media.cancel(owner(),id),req));}
    @GetMapping public Api.Body list(@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize,@RequestParam(required=false) String status,HttpServletRequest req){return ok(media.page(owner(),page,pageSize,status),req);}
    @GetMapping("/{id}") public Api.Body video(@PathVariable long id,HttpServletRequest req){return ok(media.video(owner(),id),req);}
    @GetMapping("/{id}/source-url") public Api.Body source(@PathVariable long id,HttpServletRequest req){return ok(media.sourceUrl(owner(),id),req);}
    @DeleteMapping("/{id}") public ResponseEntity<Api.Body> delete(@PathVariable long id,HttpServletRequest req){return ResponseEntity.accepted().body(ok(media.delete(owner(),id),req));}
}
