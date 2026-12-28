/**
 * A made-up equipment rental site on Spring MVC: a member applies in two steps, staff review the
 * request. It holds what misleads a reader when read too simply: staff may open what a member's own
 * session also opens, page scripts call the server through a shared helper, an integration test
 * calls the site itself, the review status comes from a parameter, one form is checked in groups,
 * a button calls an API from a form whose own address depends on a condition, and a new repair's
 * status comes from the table definition and a trigger.
 */
export default function (file) {
  const java = (name, text) =>
      file('src/main/java/rental/' + name + '.java', 'package rental;\n' + text),
    jsp = (name, text) => file('src/main/webapp/WEB-INF/jsp/' + name + '.jsp', text);
  file(
    'pom.xml',
    `<project><modelVersion>4.0.0</modelVersion><groupId>rental</groupId><artifactId>rentals</artifactId>
<dependencies><dependency><groupId>org.springframework</groupId><artifactId>spring-webmvc</artifactId></dependency></dependencies></project>`,
  );
  file(
    'src/main/webapp/WEB-INF/web.xml',
    `<web-app>
  <servlet><servlet-name>spring</servlet-name>
    <servlet-class>org.springframework.web.servlet.DispatcherServlet</servlet-class></servlet>
  <servlet-mapping><servlet-name>spring</servlet-name><url-pattern>/</url-pattern></servlet-mapping>
</web-app>`,
  );
  file(
    'src/main/resources/applicationContext.xml',
    `<beans xmlns="http://www.springframework.org/schema/beans">
  <bean id="dataSource" class="org.springframework.jndi.JndiObjectFactoryBean">
    <property name="jndiName" value="java:comp/env/jdbc/RentalDB"/>
  </bean>
</beans>`,
  );
  file(
    'src/main/resources/application.properties',
    `sms.api.url=http://sms.example.test/api/messages
push.api.url=http://push.example.test/send
asset.soap.url=http://assets.example.test/ws/registry
partner.api.url=http://partner.example.test
`,
  );
  file(
    'src/main/resources/ValidationMessages.properties',
    `rental.place.required=請填寫使用地點
rental.contact.length=聯絡人不可超過 20 字
rental.contact.required=請填寫聯絡人
`,
  );

  // ---- staff or the member's own session
  java(
    'StaffContext',
    `import javax.servlet.http.HttpServletRequest;
public final class StaffContext {
  private StaffContext() {}
  public static boolean isStaff(HttpServletRequest request) {
    return request.isUserInRole("CLERK") || request.isUserInRole("MANAGER");
  }
}`,
  );
  java(
    'RentalAccess',
    `import java.util.Set;
import javax.servlet.http.HttpServletRequest;
public class RentalAccess {
  public boolean allowed(HttpServletRequest request, long id) {
    if (StaffContext.isStaff(request)) return true;
    return granted(request, id);
  }
  public boolean granted(HttpServletRequest request, long id) {
    Set<Long> own = (Set<Long>) request.getSession().getAttribute("ownRentals");
    return own != null && own.contains(id);
  }
  public void require(HttpServletRequest request, long id) {
    if (!allowed(request, id)) throw new SecurityException("不可查看這筆租借");
  }
}`,
  );

  // ---- web
  java(
    'RentalController',
    `import javax.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.validation.BindingResult;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
@Controller
public class RentalController {
  @Autowired private RentalAccess access;
  @Autowired private RentalService rentalService;

  @RequestMapping(value = "/rentals/new", method = RequestMethod.GET)
  public String create(Model model) { model.addAttribute("rentalForm", new RentalForm()); return "rentalPlace"; }

  @RequestMapping(value = "/rentals/place", method = RequestMethod.POST)
  public String place(@Validated(RentalForm.Place.class) @ModelAttribute("rentalForm") RentalForm rentalForm, BindingResult errors) {
    return errors.hasErrors() ? "rentalPlace" : "rentalContact";
  }

  @RequestMapping(value = "/rentals", method = RequestMethod.POST)
  public String submit(@Validated({RentalForm.Place.class, RentalForm.Contact.class}) @ModelAttribute("rentalForm") RentalForm rentalForm, BindingResult errors) {
    if (errors.hasErrors()) return "rentalContact";
    rentalService.submit(rentalForm);
    return "redirect:/rentals/new";
  }

  @RequestMapping(value = "/rentals/{id}", method = RequestMethod.GET)
  public String detail(@PathVariable("id") long id, HttpServletRequest request, Model model) {
    access.require(request, id);
    model.addAttribute("staff", StaffContext.isStaff(request));
    model.addAttribute("rental", rentalService.find(id));
    return "rentalDetail";
  }

  @RequestMapping(value = "/staff/rentals/{id}/review", method = RequestMethod.POST)
  public String review(@PathVariable("id") long id, @RequestParam("status") String status, @RequestParam(value = "reason", required = false) String reason, RedirectAttributes flash) {
    try {
      rentalService.review(id, status, reason);
      flash.addFlashAttribute("message", "已更新審核狀態");
    } catch (RentalException e) {
      flash.addFlashAttribute("message", e.getMessage());
    }
    return "redirect:/rentals/" + id;
  }

  @RequestMapping(value = "/staff/rentals/{id}/cancel", method = RequestMethod.POST)
  public String cancel(@PathVariable("id") long id, HttpServletRequest request) {
    if (!request.isUserInRole("MANAGER")) throw new SecurityException("只有主管可以取消");
    rentalService.cancel(id);
    return "redirect:/rentals/" + id;
  }
}`,
  );
  java(
    'RentalAjaxController',
    `import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;
@Controller
public class RentalAjaxController {
  @Autowired private RentalService rentalService;

  @ResponseBody
  @RequestMapping(value = "/ajax/models", method = RequestMethod.GET)
  public List<String> models(@RequestParam("kind") String kind) { return rentalService.models(kind); }

  @ResponseBody
  @RequestMapping(value = "/rentals/price", method = RequestMethod.POST)
  public String price(@RequestParam("days") int days) { return String.valueOf(rentalService.price(days)); }

  @ResponseBody
  @RequestMapping(value = "/staff/files/{id}/delete", method = RequestMethod.POST)
  public String delete(@PathVariable("id") long id) { rentalService.deleteFile(id); return "ok"; }
}`,
  );
  java(
    'RentalForm',
    `import javax.validation.constraints.*;
public class RentalForm {
  public interface Place {}
  public interface Contact {}
  @NotBlank(groups = Place.class, message = "{rental.place.required}")
  private String place;
  @NotBlank(groups = Contact.class, message = "{rental.contact.required}")
  @Size(max = 20, groups = Contact.class, message = "{rental.contact.length}")
  private String contact;
  public String getPlace() { return place; }
  public void setPlace(String place) { this.place = place; }
  public String getContact() { return contact; }
  public void setContact(String contact) { this.contact = contact; }
}`,
  );

  // ---- services
  java('RentalException', `public class RentalException extends RuntimeException { public RentalException(String m) { super(m); } }`);
  java(
    'ReviewStatus',
    `public enum ReviewStatus {
  SUBMITTED("待審核"), UNDER_REVIEW("審核中"), APPROVED("已核准"), REJECTED("未核准"), CANCELLED("已取消");
  private final String label;
  ReviewStatus(String label) { this.label = label; }
  public String getLabel() { return label; }
}`,
  );
  java(
    'RentalService',
    `import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
@Service
public class RentalService {
  @Autowired private RentalDao rentalDao;
  @Autowired private NoticeService noticeService;
  @Autowired private AssetRegistryClient assetRegistryClient;
  @Autowired private PartnerClient partnerClient;

  public void submit(RentalForm form) {
    rentalDao.insert(form.getPlace(), form.getContact(), ReviewStatus.SUBMITTED.name());
    noticeService.send("0900000000", "已收到租借申請");
  }

  public void review(long id, String status, String reason) {
    ReviewStatus target;
    try {
      target = ReviewStatus.valueOf(status);
    } catch (IllegalArgumentException e) {
      throw new RentalException("請選擇有效的審核操作");
    }
    ReviewStatus expected;
    switch (target) {
      case UNDER_REVIEW:
        expected = ReviewStatus.SUBMITTED;
        break;
      case APPROVED:
        expected = ReviewStatus.UNDER_REVIEW;
        break;
      case REJECTED:
        if (reason == null || reason.trim().isEmpty()) throw new RentalException("請填寫未核准原因");
        expected = ReviewStatus.UNDER_REVIEW;
        break;
      default:
        throw new RentalException("請選擇有效的審核操作");
    }
    if (rentalDao.changeStatus(id, expected.name(), target.name()) == 0)
      throw new RentalException("目前的狀態無法執行這項操作");
    rentalDao.insertEvent(id, target, reason);
  }

  public void cancel(long id) {
    rentalDao.changeStatus(id, ReviewStatus.SUBMITTED.name(), ReviewStatus.CANCELLED.name());
    rentalDao.insertReturn(ReturnSlip.of(id, false));
  }
  public void sync(NoticeLog log) throws Exception {
    partnerClient.mail(log);
    partnerClient.points("1");
    partnerClient.stock();
    partnerClient.owner();
    partnerClient.place();
  }
  public Object find(long id) { assetRegistryClient.find(String.valueOf(id)); return rentalDao.find(id); }
  public List<String> models(String kind) { return rentalDao.models(kind); }
  public int price(int days) { return days * 300; }
  public void deleteFile(long id) {
    rentalDao.deleteFile(id);
    try { sync(new NoticeLog("0900000000", "附件已刪除")); } catch (Exception e) { throw new IllegalStateException(e); }
  }
}`,
  );
  java(
    'RentalDao',
    `import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
@Repository
public class RentalDao {
  @Autowired private JdbcTemplate jdbcTemplate;
  public void insert(String place, String contact, String status) {
    jdbcTemplate.update("INSERT INTO rentals (place, contact, status) VALUES (?, ?, ?)", place, contact, status);
  }
  public int changeStatus(long id, String expected, String target) {
    return jdbcTemplate.update("UPDATE rentals SET status = ? WHERE id = ? AND status = ?", target, id, expected);
  }
  public void insertEvent(long id, ReviewStatus status, String reason) {
    jdbcTemplate.update("INSERT INTO review_events (rental_id, status, reason) VALUES (?, ?, ?)", id, status.name(), reason);
  }
  public Object find(long id) { return jdbcTemplate.queryForMap("SELECT id, place, contact, status FROM rentals WHERE id = ?", id); }
  public List<String> models(String kind) { return jdbcTemplate.queryForList("SELECT model FROM equipment WHERE kind = ?", String.class, kind); }
  public void deleteFile(long id) { jdbcTemplate.update("DELETE FROM rental_files WHERE id = ?", id); }
  public void insertReturn(ReturnSlip slip) {
    jdbcTemplate.update("INSERT INTO return_slips (rental_id, state) VALUES (?, ?)", slip.getRentalId(), slip.getState());
  }
  public void insertNotice(NoticeLog log) {
    jdbcTemplate.update("INSERT INTO notice_logs (receiver, body, status) VALUES (?, ?, ?)", log.getReceiver(), log.getBody(), log.getStatus());
  }
}`,
  );
  java(
    'NoticeLog',
    `public class NoticeLog {
  private String receiver;
  private String body;
  private String status;
  public NoticeLog(String receiver, String body) { this.receiver = receiver; this.body = body; }
  public String getReceiver() { return receiver; }
  public String getBody() { return body; }
  public String getStatus() { return status; }
  public void setStatus(String status) { this.status = status; }
}`,
  );
  java(
    'ReturnSlip',
    `public class ReturnSlip {
  private long rentalId;
  private String state;
  public static ReturnSlip of(long rentalId, boolean checked) {
    ReturnSlip slip = new ReturnSlip();
    slip.rentalId = rentalId;
    if (checked) slip.setState("CHECKED");
    else slip.setState("WAITING");
    return slip;
  }
  public long getRentalId() { return rentalId; }
  public String getState() { return state; }
  public void setState(String state) { this.state = state; }
}`,
  );
  java(
    'NoticeService',
    `import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
@Service
public class NoticeService {
  @Autowired private SmsClient smsClient;
  @Autowired private PushClient pushClient;
  @Autowired private RentalDao rentalDao;
  public void send(String receiver, String body) {
    NoticeLog log = new NoticeLog(receiver, body);
    boolean sent = smsClient.send(receiver, body);
    log.setStatus(sent ? "SENT" : "FAILED");
    if (!sent) pushClient.push(receiver, body);
    rentalDao.insertNotice(log);
  }
}`,
  );

  // ---- repairs: one page to add and to edit, and a status the program never writes at first
  java(
    'RepairController',
    `import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
@Controller
@RequestMapping("/repairs")
public class RepairController {
  @Autowired private RepairDao repairDao;
  @GetMapping("/new") public String create(Model model) { model.addAttribute("creating", true); return "repairEdit"; }
  @GetMapping("/{id}/edit") public String edit(@PathVariable("id") long id, Model model) { model.addAttribute("creating", false); return "repairEdit"; }
  @GetMapping("/check") @ResponseBody public String check(@RequestParam("serial") String serial) { return repairDao.exists(serial) ? "used" : "free"; }
  @PostMapping("/create") public String save(@RequestParam("serial") String serial) { repairDao.insert(serial); return "redirect:/repairs/new"; }
  @PostMapping("/update") public String update(@RequestParam("id") long id) { repairDao.finish(id); return "redirect:/repairs/new"; }
}`,
  );
  java(
    'RepairDao',
    `import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
@Repository
public class RepairDao {
  @Autowired private JdbcTemplate jdbcTemplate;
  public boolean exists(String serial) { return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM repairs WHERE serial = ?", Integer.class, serial) > 0; }
  public void insert(String serial) { jdbcTemplate.update("INSERT INTO repairs (serial) VALUES (?)", serial); }
  public void finish(long id) { jdbcTemplate.update("UPDATE repairs SET status = 'REPAIRED' WHERE id = ? AND status = 'REPORTED'", id); }
}`,
  );
  file(
    'database/001-repairs.sql',
    `CREATE TABLE repairs (
  id INT PRIMARY KEY,
  serial VARCHAR(20) NOT NULL,
  priority INT DEFAULT 3 COMMENT 'default 9 before 2020',
  door_password VARCHAR(20) DEFAULT 'hidden-default',
  created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
`,
  );
  file(
    'database/002-status.sql',
    `ALTER TABLE repairs ADD COLUMN status VARCHAR(20) NOT NULL DEFAULT 'REPORTED';
CREATE TABLE repair_events (id INT PRIMARY KEY, repair_id INT, status VARCHAR(20));
-- what was there before
INSERT INTO repair_events (repair_id, status) SELECT id, status FROM repairs;
UPDATE repairs SET status = 'ARCHIVED' WHERE created_at < '2020-01-01';
CREATE TRIGGER repairs_reported AFTER INSERT ON repairs FOR EACH ROW
BEGIN
  INSERT INTO repair_events (repair_id, status) VALUES (NEW.id, 'REPORTED');
END;
CREATE TABLE after_trigger (id INT);
`,
  );

  // ---- other servers
  java(
    'SmsClient',
    `import java.util.HashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;
@Component
public class SmsClient {
  @Value("@{sms.api.url}") private String url;
  private final RestTemplate restTemplate = new RestTemplate();
  public boolean send(String phone, String text) {
    Map<String, Object> body = new HashMap<>();
    body.put("phone", phone);
    body.put("text", text);
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    ResponseEntity<Map> response = restTemplate.postForEntity(url, new HttpEntity<>(body, headers), Map.class);
    Map<?, ?> result = response.getBody();
    return result != null && "OK".equals(result.get("code")) && result.get("messageId") != null;
  }
}`,
  );
  java(
    'PushClient',
    `import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
@Component
public class PushClient {
  @Value("@{push.api.url}") private String url;
  public String push(String receiver, String text) {
    try {
      HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
      connection.setRequestMethod("POST");
      connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
      connection.setDoOutput(true);
      String form = "to=" + URLEncoder.encode(receiver, "UTF-8") + "&message=" + URLEncoder.encode(text, "UTF-8");
      try (OutputStream out = connection.getOutputStream()) { out.write(form.getBytes("UTF-8")); }
      try (InputStream in = connection.getInputStream()) {
        JsonNode answer = new ObjectMapper().readTree(in);
        return answer.path("ticket").path("no").asText();
      }
    } catch (Exception e) { return null; }
  }
}`,
  );
  java(
    'AssetRegistryClient',
    `import java.io.ByteArrayInputStream;
import java.util.HashMap;
import java.util.Map;
import javax.xml.parsers.DocumentBuilderFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
@Component
public class AssetRegistryClient {
  private static final String NS = "urn:example:assets";
  @Value("@{asset.soap.url}") private String url;
  private final RestTemplate restTemplate = new RestTemplate();
  public Map<String, String> find(String assetNo) {
    String envelope = "<soapenv:Envelope xmlns:soapenv=\\"http://schemas.xmlsoap.org/soap/envelope/\\"><soapenv:Body>"
        + "<findAsset xmlns=\\"" + NS + "\\"><assetNo>" + assetNo + "</assetNo></findAsset></soapenv:Body></soapenv:Envelope>";
    String answer = restTemplate.postForObject(url, new HttpEntity<>(envelope, new HttpHeaders()), String.class);
    return parse(answer);
  }
  private Map<String, String> parse(String xml) {
    try {
      DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
      factory.setNamespaceAware(true);
      Document document = factory.newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes("UTF-8")));
      NodeList assets = document.getElementsByTagNameNS(NS, "asset");
      if (assets.getLength() == 0) return null;
      Element asset = (Element) assets.item(0);
      Map<String, String> result = new HashMap<>();
      result.put("brand", text(asset, "brand"));
      result.put("model", text(asset, "modelName"));
      result.put("state", asset.getAttribute("state"));
      return result;
    } catch (Exception e) { throw new IllegalStateException(e); }
  }
  private static String text(Element parent, String name) {
    NodeList found = parent.getElementsByTagNameNS(NS, name);
    return found.getLength() == 0 ? null : found.item(0).getTextContent();
  }
}`,
  );

  const env = (operation) =>
    `"<x:Envelope xmlns:x=\\"http://schemas.xmlsoap.org/soap/envelope/\\"><x:Body><${operation}/></x:Body></x:Envelope>"`;
  // The same exchanges written other ways, one method each.
  java(
    'PartnerClient',
    `import java.io.ByteArrayInputStream;
import java.io.StringReader;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamReader;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
@Component
public class PartnerClient {
  @Value("@{partner.api.url}") private String url;
  private final RestTemplate restTemplate = new RestTemplate();
  private final ObjectMapper mapper = new ObjectMapper();
  public String mail(NoticeLog log) throws Exception {
    return read(restTemplate.postForEntity(url + "/mail", entity(log), String.class).getBody(), "mailId");
  }
  private HttpEntity<Map<String, Object>> entity(NoticeLog log) {
    HttpHeaders headers = new HttpHeaders();
    headers.setContentType(MediaType.APPLICATION_JSON);
    Map<String, Object> body = new HashMap<>();
    body.put("address", log.getReceiver());
    body.put("content", log.getBody());
    return new HttpEntity<>(body, headers);
  }
  private String read(String json, String key) throws Exception { return mapper.readTree(json).path(key).asText(); }
  public Object points(String member) {
    Map<String, Object> answer = restTemplate.exchange(url + "/points", HttpMethod.POST, new HttpEntity<>(Map.of("member", member)), new ParameterizedTypeReference<Map<String, Object>>() {}).getBody();
    return ((Map<?, ?>) answer.get("data")).get("balance");
  }
  public String stock() throws Exception {
    String answer = restTemplate.postForObject(url + "/stock", ${env('getStock')}, String.class);
    Document document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(new ByteArrayInputStream(answer.getBytes("UTF-8")));
    NodeList found = document.getElementsByTagNameNS("*", "stock");
    Map<String, String> values = children((Element) found.item(0));
    return values.get("shelf") + values.get("quantity");
  }
  private Map<String, String> children(Element parent) {
    Map<String, String> result = new HashMap<>();
    NodeList list = parent.getChildNodes();
    for (int i = 0; i < list.getLength(); i++) result.put(list.item(i).getLocalName(), list.item(i).getTextContent());
    return result;
  }
  public String owner() {
    String answer = restTemplate.postForObject(url + "/owner", ${env('getOwner')}, String.class);
    return tag(answer, "ownerName") + tag(answer, "ownerUnit");
  }
  private String tag(String xml, String name) {
    Matcher matcher = Pattern.compile("<(?:\\\\w+:)?" + name + ">(.*?)</").matcher(xml);
    return matcher.find() ? matcher.group(1) : null;
  }
  public String place() throws Exception {
    String answer = restTemplate.postForObject(url + "/place", ${env('getPlace')}, String.class);
    XMLStreamReader reader = XMLInputFactory.newInstance().createXMLStreamReader(new StringReader(answer));
    String city = null;
    while (reader.hasNext()) {
      if (reader.next() != XMLStreamReader.START_ELEMENT) continue;
      switch (reader.getLocalName()) {
        case "city": city = reader.getElementText(); break;
        case "street": city += reader.getElementText(); break;
        default: break;
      }
    }
    return city;
  }
}`,
  );

  // ---- a test that calls the site itself
  file(
    'src/runtime-test/java/rental/SiteIT.java',
    `package rental;
import java.net.HttpURLConnection;
import java.net.URL;
import java.sql.DriverManager;
import org.junit.Test;
public class SiteIT {
  @Test public void submits() throws Exception {
    DriverManager.getConnection("jdbc:h2:mem:site").createStatement().executeUpdate("CREATE TABLE probe_only (id INT)");
    HttpURLConnection c = (HttpURLConnection) new URL("http://localhost:8080/rentals").openConnection();
    c.setRequestMethod("POST");
    c.getInputStream();
  }
}`,
  );
  file('src/runtime-test/resources/probe.sql', 'CREATE TABLE probe_only (id INT PRIMARY KEY);');

  // ---- pages
  const scriptlet = '<%= request.getContextPath() %>';
  const page = (body, script, context) => `<%@ taglib prefix="c" uri="http://java.sun.com/jsp/jstl/core" %>
<html><head><title>租借</title>
<script>${context}</script>
<script src="@{pageContext.request.contextPath}/js/common.js"></script>
<script src="@{pageContext.request.contextPath}/js/${script}.js"></script></head>
<body>${body}</body></html>`;
  jsp(
    'rentalPlace',
    page(
      `<h1>使用地點</h1><form method="post" action="@{pageContext.request.contextPath}/rentals/place">
<select id="kind"><option value="A">投影機</option></select><select id="model"></select>
<input name="place" maxlength="40"><input id="days" name="days"><button type="button" id="calc">試算</button><button>下一步</button></form>`,
      'rental',
      "var contextPath = '@{pageContext.request.contextPath}';",
    ),
  );
  jsp(
    'rentalContact',
    page(
      `<h1>聯絡人</h1><form method="post" action="@{pageContext.request.contextPath}/rentals"><input name="contact"><button>送出</button></form>`,
      'rental',
      `var contextPath = '${scriptlet}';`,
    ),
  );
  jsp(
    'rentalDetail',
    page(
      `<h1>租借明細</h1><p>@{message}</p><c:if test="@{staff and not empty rental}"><form method="post" action="@{pageContext.request.contextPath}/staff/rentals/@{rental.id}/review">
<input name="reason"><button name="status" value="APPROVED">核准</button></form>
<form method="post" action="${scriptlet}/staff/rentals/@{rental.id}/cancel"><button>取消租借</button></form>
<button type="button" onclick="removeFile(@{rental.fileId})">刪除附件</button></c:if>`,
      'detail',
      "window.contextPath = '@{pageContext.request.contextPath}';",
    ),
  );
  jsp(
    'repairEdit',
    page(
      `<c:url var="saveUrl" value="@{creating ? '/repairs/create' : '/repairs/update'}"/><h1>報修</h1>
<form method="post" action="@{saveUrl}"><input id="serial" name="serial"><c:if test="@{creating}"><button type="button" onclick="checkSerial()">檢查序號</button></c:if><button type="submit">存檔</button></form>`,
      'repair',
      "var contextPath = '@{pageContext.request.contextPath}';",
    ),
  );
  file(
    'src/main/webapp/js/repair.js',
    `function checkSerial() {
  var serial = $.trim($('#serial').val());
  $.getJSON(contextPath + '/repairs/check', { serial: serial }, function (result) { $('#serialMessage').text(result); });
}
`,
  );
  file(
    'src/main/webapp/js/common.js',
    `function url(path) { return contextPath + path; }
function post(path, data, done) {
  $.ajax({ url: contextPath + path, type: 'POST', data: data }).done(done);
}
`,
  );
  file(
    'src/main/webapp/js/rental.js',
    `$(function () {
  $('#kind').on('change', function () {
    $.getJSON(contextPath + '/ajax/models', { kind: $(this).val() }, function (list) { $('#model').empty(); });
  });
  $('#calc').on('click', function () {
    post('/rentals/price', { days: $('#days').val() }, function (price) { $('#total').text(price); });
  });
});
`,
  );
  file(
    'src/main/webapp/js/detail.js',
    `function removeFile(id) {
  post('/staff/files/' + id + '/delete', {}, function () { location.reload(); });
}
`,
  );
}
