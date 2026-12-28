/**
 * A made-up ordering application on Spring MVC: a member submits an order, a supervisor approves
 * it, a cashier takes the payment. Its services reach a database by JdbcTemplate, MyBatis and
 * Hibernate, and other servers by SOAP (generated client, hand-written envelope) and REST.
 */
export const secrets = ['Sup3rS3cret!', 'ws-user-01', 'tok-998877', 'db_owner_login'];

export default function (file) {
  const java = (name, text) => file('src/main/java/shop/' + name + '.java', 'package shop;\n' + text);
  const jsp = (name, text) => file('src/main/webapp/WEB-INF/jsp/' + name + '.jsp', text);
  file(
    'pom.xml',
    `<project><modelVersion>4.0.0</modelVersion><groupId>shop</groupId><artifactId>orders</artifactId>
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
    `<beans xmlns="http://www.springframework.org/schema/beans" xmlns:p="http://www.springframework.org/schema/p">
  <bean id="dataSource" class="org.apache.commons.dbcp.BasicDataSource">
    <property name="driverClassName" value="oracle.jdbc.OracleDriver"/>
    <property name="url" value="@{jdbc.url}"/>
    <property name="username" value="db_owner_login"/>
    <property name="password" value="Sup3rS3cret!"/>
  </bean>
  <bean id="messageSource" class="org.springframework.context.support.ResourceBundleMessageSource">
    <property name="basename" value="messages"/>
  </bean>
  <bean id="stockClient" class="org.springframework.remoting.jaxws.JaxWsPortProxyFactoryBean">
    <property name="serviceInterface" value="shop.ws.StockPortType"/>
    <property name="endpointAddress" value="@{stock.ws.url}"/>
  </bean>
  <bean id="pointGateway" class="org.springframework.remoting.jaxws.JaxWsPortProxyFactoryBean">
    <property name="serviceInterface" value="partner.points.PointPortType"/>
    <property name="endpointAddress" value="@{point.ws.url}"/>
  </bean>
  <bean id="auditDao" class="shop.AuditDao">
    <property name="insertSql" value="INSERT INTO AUDIT_LOG (ACTION, ACTOR, LOGGED_AT) VALUES (?, ?, SYSDATE)"/>
  </bean>
  <security:http xmlns:security="http://www.springframework.org/schema/security">
    <security:intercept-url pattern="/order/points" access="permitAll"/>
    <security:intercept-url pattern="/order/**" access="isAuthenticated()"/>
  </security:http>
</beans>`,
  );
  file(
    'src/main/resources/service.properties',
    `jdbc.url=jdbc:oracle:thin:db_owner_login/Sup3rS3cret!@db.example.test:1521:SHOP
stock.ws.url=http://stock.example.test/services/StockService
point.ws.url=http://points.example.test/ws/PointService
credit.ws.url=https://ws-user-01:Sup3rS3cret!@credit.example.test/CreditService
credit.ws.password=Sup3rS3cret!
notify.api.base=https://notify.example.test/v1
`,
  );
  file(
    'src/main/resources/messages.properties',
    `order.quantity.range=數量必須介於 {min} 到 {max}
order.phone.pattern=電話格式不正確
order.name.required=請輸入收件人
order.notFound=找不到訂單
`,
  );
  file(
    'src/main/resources/db/schema.sql',
    `-- Order tables
CREATE TABLE SHOP.CUSTOMER_ORDER (
  ORDER_ID NUMBER(10) NOT NULL,
  RECEIVER VARCHAR2(60) NOT NULL,
  PHONE VARCHAR2(20),
  QUANTITY NUMBER(3) DEFAULT 1 NOT NULL,
  AMOUNT NUMBER(10,2),
  STATUS CHAR(1) NOT NULL,
  CONSTRAINT PK_ORDER PRIMARY KEY (ORDER_ID)
);
COMMENT ON TABLE SHOP.CUSTOMER_ORDER IS '客戶訂單';
COMMENT ON COLUMN SHOP.CUSTOMER_ORDER.STATUS IS '狀態 S 已送出 A 已核准 P 已付款';
`,
  );

  // ---- web
  java(
    'BaseController',
    `import org.springframework.beans.factory.annotation.Autowired;
public abstract class BaseController {
  @Autowired protected OrderService orderService;
  protected AuditDao auditDao;
}`,
  );
  java(
    'OrderController',
    `import javax.validation.Valid;
import org.springframework.stereotype.Controller;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.ui.Model;
import org.springframework.validation.BindingResult;
import org.springframework.web.bind.annotation.*;
@Controller
public class OrderController extends BaseController {
  @RequestMapping(value = "/order/new", method = RequestMethod.GET)
  public String create(Model model) { model.addAttribute("orderForm", new OrderForm()); return "orderForm"; }

  @RequestMapping(value = "/order", method = RequestMethod.POST)
  public String submit(@Valid @ModelAttribute("orderForm") OrderForm orderForm, BindingResult errors) {
    if (errors.hasErrors()) return "orderForm";
    Order order = new Order();
    order.setReceiver(orderForm.getReceiver());
    order.setQuantity(orderForm.getQuantity());
    orderService.submit(order);
    return "redirect:/order/list";
  }

  @RequestMapping(value = "/order/list", method = RequestMethod.GET)
  public String list(@RequestParam(value = "status", required = false) String status, Model model) {
    model.addAttribute("orders", orderService.search(status, "ORDER_ID"));
    return "orderList";
  }

  @PreAuthorize("hasRole('SUPERVISOR')")
  @RequestMapping(value = "/order/{id}/approve", method = RequestMethod.POST)
  public String approve(@PathVariable("id") long id) {
    orderService.approve(id);
    return "redirect:/order/list";
  }

  @PreAuthorize("hasAnyRole('CASHIER', 'SUPERVISOR')")
  @RequestMapping(value = "/order/{id}/pay", method = RequestMethod.POST)
  public String pay(@PathVariable("id") long id, @RequestParam("cardToken") String cardToken) {
    PaymentService payments = new PaymentService(orderService);
    payments.pay(id, cardToken);
    return "redirect:/order/list";
  }

  @RequestMapping(value = "/order/points", method = RequestMethod.GET)
  public String points(@RequestParam("member") String member, Model model) {
    model.addAttribute("points", orderService.points(member));
    return "orderList";
  }
}`,
  );
  java(
    'LegacyController',
    `import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;
@Controller
public class LegacyController extends partner.web.PartnerBaseController {
  @RequestMapping(value = "/legacy/report", method = RequestMethod.GET)
  public String report(@RequestParam("month") String month) {
    reportFacade.build(month);
    return "orderList";
  }
}`,
  );
  java(
    'OrderForm',
    `import javax.validation.constraints.*;
public class OrderForm {
  @NotNull(message = "{order.name.required}") @Size(max = OrderLimits.RECEIVER) private String receiver;
  @Min(value = 1, message = "{order.quantity.range}") @Max(value = 99, message = "{order.quantity.range}") private int quantity;
  @Pattern(regexp = "09[0-9]{8}", message = "{order.phone.pattern}") private String phone;
  private String note;
  public String getReceiver() { return receiver; } public void setReceiver(String v) { receiver = v; }
  public int getQuantity() { return quantity; } public void setQuantity(int v) { quantity = v; }
  public String getPhone() { return phone; } public void setPhone(String v) { phone = v; }
  public String getNote() { return note; } public void setNote(String v) { note = v; }
}`,
  );
  java(
    'Order',
    `public class Order {
  private long id; private String receiver; private int quantity; private java.math.BigDecimal amount; private String status;
  public long getId() { return id; } public void setId(long v) { id = v; }
  public String getReceiver() { return receiver; } public void setReceiver(String v) { receiver = v; }
  public int getQuantity() { return quantity; } public void setQuantity(int v) { quantity = v; }
  public java.math.BigDecimal getAmount() { return amount; } public void setAmount(java.math.BigDecimal v) { amount = v; }
  public String getStatus() { return status; } public void setStatus(String v) { status = v; }
}`,
  );
  java('OrderLimits', `public interface OrderLimits { int RECEIVER = 60; int APPROVABLE = 1_000_000; }`);
  java(
    'OrderStatus',
    `public final class OrderStatus {
  public static final String SUBMITTED = "S";
  public static final String APPROVED = "A";
  public static final String PAID = "P";
}`,
  );

  // ---- services
  java(
    'OrderService',
    `import java.util.List;
public interface OrderService {
  void submit(Order order);
  List<Order> search(String status, String sort);
  void approve(long id);
  void markPaid(long id, String receipt);
  Order find(long id);
  int points(String member);
}`,
  );
  java(
    'OrderServiceImpl',
    `import java.math.BigDecimal;
import java.util.List;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
@Service
public class OrderServiceImpl implements OrderService {
  @Autowired private OrderDao orderDao;
  @Autowired private shop.ws.StockPortType stockClient;
  @Autowired private partner.points.PointPortType pointGateway;
  @Autowired private AuditDao auditDao;
  @Autowired private RateMapper rateMapper;

  public void submit(Order order) {
    order.setAmount(PriceCalculator.total(order.getQuantity(), rateMapper.findRate("STD")));
    order.setStatus(OrderStatus.SUBMITTED);
    shop.ws.ReserveRequest request = new shop.ws.ReserveRequest();
    stockClient.reserve(request);
    orderDao.insert(order);
    auditDao.log("SUBMIT", order.getReceiver());
  }
  public List<Order> search(String status, String sort) { return orderDao.search(status, sort); }
  public void approve(long id) {
    orderDao.updateStatus(id, OrderStatus.APPROVED);
    Notifier.send(id, "approved");
  }
  public void markPaid(long id, String receipt) { orderDao.updatePaid(id, receipt); }
  public Order find(long id) { return orderDao.find(id); }
  public int points(String member) { return pointGateway.balance(member); }
}`,
  );
  java(
    'PriceCalculator',
    `import java.math.BigDecimal;
public final class PriceCalculator {
  static final BigDecimal SHIPPING = new BigDecimal("80");
  public static BigDecimal total(int quantity, BigDecimal rate) {
    BigDecimal base = rate.multiply(BigDecimal.valueOf(quantity));
    return base.add(SHIPPING);
  }
}`,
  );
  java(
    'PaymentService',
    `public class PaymentService {
  private final OrderService orders;
  private final CreditClient credit = new CreditClient();
  public PaymentService(OrderService orders) { this.orders = orders; }
  public void pay(long id, String cardToken) {
    Order order = orders.find(id);
    if (order == null) throw new IllegalStateException("order.notFound");
    String receipt = credit.charge(order.getId(), order.getAmount().toString(), cardToken);
    orders.markPaid(id, receipt);
  }
}`,
  );

  // ---- other servers
  java(
    'CreditClient',
    `import java.io.*;
import java.net.*;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.*;
public class CreditClient {
  private static final String NS = "http://credit.example.test/types";
  public String charge(long orderId, String amount, String token) {
    StringBuffer xml = new StringBuffer();
    xml.append("<soapenv:Envelope xmlns:soapenv=\\"http://schemas.xmlsoap.org/soap/envelope/\\" xmlns:c=\\"" + NS + "\\">");
    xml.append("<soapenv:Header><c:Auth><c:userId>ws-user-01</c:userId><c:password>Sup3rS3cret!</c:password></c:Auth></soapenv:Header>");
    xml.append("<soapenv:Body><c:ChargeRequest version=\\"2\\">");
    xml.append("<c:orderNo>").append(orderId).append("</c:orderNo>");
    xml.append("<c:payment><c:amount>").append(amount).append("</c:amount><c:currency>TWD</c:currency>");
    xml.append("<c:token>").append(token).append("</c:token></c:payment>");
    xml.append("</c:ChargeRequest></soapenv:Body></soapenv:Envelope>");
    return parse(post(AppConfig.get("credit.ws.url"), xml.toString()));
  }
  private String post(String address, String body) {
    try {
      HttpURLConnection connection = (HttpURLConnection) new URL(address).openConnection();
      connection.setRequestMethod("POST");
      connection.setRequestProperty("Content-Type", "text/xml; charset=UTF-8");
      connection.setRequestProperty("SOAPAction", "urn:charge");
      connection.setDoOutput(true);
      OutputStream out = connection.getOutputStream();
      out.write(body.getBytes("UTF-8"));
      out.close();
      return IoUtil.read(connection.getInputStream());
    } catch (IOException e) { throw new IllegalStateException(e); }
  }
  private String parse(String response) {
    Document document = Xml.parse(response);
    String code = document.getElementsByTagName("resultCode").item(0).getTextContent();
    if (!"0000".equals(code)) throw new IllegalStateException(code);
    return document.getElementsByTagName("receiptNo").item(0).getTextContent();
  }
}`,
  );
  java(
    'Notifier',
    `import org.springframework.web.client.RestTemplate;
import org.springframework.http.HttpEntity;
import org.json.JSONObject;
public class Notifier {
  private static final String BASE = AppConfig.get("notify.api.base");
  public static void send(long id, String event) {
    JSONObject target = new JSONObject();
    target.put("orderId", id);
    JSONObject body = new JSONObject();
    body.put("event", event);
    body.put("target", target);
    RestTemplate rest = new RestTemplate();
    NotifyResult result = rest.postForObject(BASE + "/messages?channel=mail", new HttpEntity(body.toString()), NotifyResult.class);
  }
}`,
  );
  java(
    'NotifyResult',
    `public class NotifyResult { private String messageId; private boolean accepted;
  public String getMessageId() { return messageId; } public boolean isAccepted() { return accepted; } }`,
  );
  java(
    'AppConfig',
    `import java.util.Properties;
public class AppConfig { private static final Properties P = new Properties();
  public static String get(String key) { return P.getProperty(key); } }`,
  );
  file(
    'src/main/java/shop/ws/StockPortType.java',
    `package shop.ws;
import javax.jws.*;
@WebService(name = "StockPortType", targetNamespace = "http://stock.example.test/service")
public interface StockPortType {
  @WebMethod(action = "urn:reserve")
  @WebResult(name = "ReserveResponse")
  ReserveResponse reserve(@WebParam(name = "ReserveRequest") ReserveRequest request);
}`,
  );
  file(
    'src/main/java/shop/ws/ReserveRequest.java',
    `package shop.ws;
public class ReserveRequest { protected String warehouse; protected java.util.List<StockItem> items; }`,
  );
  file(
    'src/main/java/shop/ws/ReserveResponse.java',
    `package shop.ws;
public class ReserveResponse { protected String reservationNo; protected String status; }`,
  );
  file(
    'src/main/java/shop/ws/StockItem.java',
    `package shop.ws;
public class StockItem { protected String sku; protected int quantity; }`,
  );
  file(
    'src/main/resources/wsdl/StockService.wsdl',
    `<?xml version="1.0" encoding="UTF-8"?>
<wsdl:definitions name="StockService" targetNamespace="http://stock.example.test/service"
    xmlns:wsdl="http://schemas.xmlsoap.org/wsdl/" xmlns:soap="http://schemas.xmlsoap.org/wsdl/soap/"
    xmlns:tns="http://stock.example.test/service" xmlns:t="http://stock.example.test/types">
  <wsdl:types>
    <xsd:schema xmlns:xsd="http://www.w3.org/2001/XMLSchema" targetNamespace="http://stock.example.test/types"
        elementFormDefault="qualified">
      <xsd:simpleType name="Sku"><xsd:restriction base="xsd:string"><xsd:maxLength value="12"/></xsd:restriction></xsd:simpleType>
      <xsd:simpleType name="ReserveStatus"><xsd:restriction base="xsd:string">
        <xsd:enumeration value="HELD"/><xsd:enumeration value="SHORT"/></xsd:restriction></xsd:simpleType>
      <xsd:complexType name="Item"><xsd:sequence>
        <xsd:element name="sku" type="t:Sku"/>
        <xsd:element name="quantity" type="xsd:int"/>
      </xsd:sequence><xsd:attribute name="lineNo" type="xsd:int" use="required"/></xsd:complexType>
      <xsd:element name="ReserveRequest"><xsd:complexType><xsd:sequence>
        <xsd:element name="warehouse" type="xsd:string" minOccurs="0"/>
        <xsd:element name="items" type="t:Item" maxOccurs="unbounded"/>
      </xsd:sequence></xsd:complexType></xsd:element>
      <xsd:element name="ReserveResponse"><xsd:complexType><xsd:sequence>
        <xsd:element name="reservationNo" type="xsd:string"/>
        <xsd:element name="status" type="t:ReserveStatus"/>
      </xsd:sequence></xsd:complexType></xsd:element>
      <xsd:element name="StockFault"><xsd:complexType><xsd:sequence>
        <xsd:element name="code" type="xsd:string"/></xsd:sequence></xsd:complexType></xsd:element>
    </xsd:schema>
  </wsdl:types>
  <wsdl:message name="ReserveIn"><wsdl:part name="body" element="t:ReserveRequest"/></wsdl:message>
  <wsdl:message name="ReserveOut"><wsdl:part name="body" element="t:ReserveResponse"/></wsdl:message>
  <wsdl:message name="ReserveFault"><wsdl:part name="fault" element="t:StockFault"/></wsdl:message>
  <wsdl:portType name="StockPortType">
    <wsdl:operation name="reserve"><wsdl:input message="tns:ReserveIn"/><wsdl:output message="tns:ReserveOut"/>
      <wsdl:fault name="fault" message="tns:ReserveFault"/></wsdl:operation>
  </wsdl:portType>
  <wsdl:binding name="StockBinding" type="tns:StockPortType">
    <soap:binding transport="http://schemas.xmlsoap.org/soap/http" style="document"/>
    <wsdl:operation name="reserve"><soap:operation soapAction="urn:reserve"/>
      <wsdl:input><soap:body use="literal"/></wsdl:input><wsdl:output><soap:body use="literal"/></wsdl:output></wsdl:operation>
  </wsdl:binding>
  <wsdl:service name="StockService"><wsdl:port name="StockPort" binding="tns:StockBinding">
    <soap:address location="http://localhost:8080/services/StockService"/></wsdl:port></wsdl:service>
</wsdl:definitions>`,
  );

  // ---- database
  java(
    'BaseDao',
    `import org.springframework.jdbc.core.JdbcTemplate;
public abstract class BaseDao { protected JdbcTemplate jdbcTemplate; protected static final String TABLE = "SHOP.CUSTOMER_ORDER"; }`,
  );
  java(
    'OrderDao',
    `import java.sql.*;
import java.util.*;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
@Repository
public class OrderDao extends BaseDao {
  private static final String INSERT = "INSERT INTO " + TABLE
      + " (ORDER_ID, RECEIVER, QUANTITY, AMOUNT, STATUS) VALUES (SHOP.ORDER_SEQ.NEXTVAL, ?, ?, ?, ?)";
  public void insert(Order order) {
    jdbcTemplate.update(INSERT, order.getReceiver(), order.getQuantity(), order.getAmount(), order.getStatus());
  }
  public List<Order> search(String status, String sort) {
    StringBuilder sql = new StringBuilder("SELECT O.ORDER_ID, O.RECEIVER, O.STATUS, P.RECEIPT_NO FROM CUSTOMER_ORDER O ");
    sql.append("LEFT JOIN PAYMENT P ON P.ORDER_ID = O.ORDER_ID WHERE 1 = 1");
    List<Object> values = new ArrayList<Object>();
    if (status != null) { sql.append(" AND O.STATUS = ?"); values.add(status); }
    sql.append(" ORDER BY ").append(sort);
    return jdbcTemplate.query(sql.toString(), values.toArray(), new OrderRowMapper());
  }
  public Order find(long id) {
    List<Order> found = jdbcTemplate.query("SELECT * FROM SHOP.CUSTOMER_ORDER WHERE ORDER_ID = ?", new Object[] { id }, new OrderRowMapper());
    return found.isEmpty() ? null : found.get(0);
  }
  public void updateStatus(long id, String status) {
    jdbcTemplate.update("UPDATE SHOP.CUSTOMER_ORDER SET STATUS = ? WHERE ORDER_ID = ?", status, id);
  }
  public void updatePaid(long id, String receipt) {
    jdbcTemplate.update("UPDATE SHOP.CUSTOMER_ORDER SET STATUS = 'P' WHERE ORDER_ID = ?", id);
    jdbcTemplate.update("INSERT INTO PAYMENT (ORDER_ID, RECEIPT_NO, PAID_AT) VALUES (?, ?, SYSDATE)", id, receipt);
  }
  public List<Map<String, Object>> archive(String table) {
    return jdbcTemplate.queryForList("SELECT ORDER_ID FROM " + table + " WHERE ARCHIVED = 'Y'");
  }
  static class OrderRowMapper implements RowMapper<Order> {
    public Order mapRow(ResultSet rs, int row) throws SQLException {
      Order order = new Order();
      order.setId(rs.getLong("ORDER_ID"));
      order.setReceiver(rs.getString("RECEIVER"));
      order.setStatus(rs.getString("STATUS"));
      return order;
    }
  }
}`,
  );
  java(
    'AuditDao',
    `public class AuditDao extends BaseDao {
  private String insertSql;
  public void setInsertSql(String insertSql) { this.insertSql = insertSql; }
  public void log(String action, String actor) { jdbcTemplate.update(insertSql, action, actor); }
}`,
  );
  java(
    'RateMapper',
    `public interface RateMapper { java.math.BigDecimal findRate(String code); }`,
  );
  file(
    'src/main/resources/mapper/RateMapper.xml',
    `<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE mapper PUBLIC "-//mybatis.org//DTD Mapper 3.0//EN" "http://mybatis.org/dtd/mybatis-3-mapper.dtd">
<mapper namespace="shop.RateMapper">
  <select id="findRate" resultType="java.math.BigDecimal">
    SELECT RATE FROM PRICE_RATE WHERE RATE_CODE = #{code} <if test="code != null">AND ENABLED = 'Y'</if>
  </select>
</mapper>`,
  );

  // ---- pages
  jsp(
    'orderForm',
    `<%@ taglib prefix="form" uri="http://www.springframework.org/tags/form"%>
<h1>新增訂單</h1>
<form:form modelAttribute="orderForm" method="post" action="@{pageContext.request.contextPath}/order">
  <form:input path="receiver" maxlength="60"/><form:input path="quantity"/><form:input path="phone"/>
  <form:textarea path="note"/><button type="submit">送出訂單</button>
</form:form>`,
  );
  jsp(
    'orderList',
    `<h1>訂單清單</h1><a href="@{pageContext.request.contextPath}/order/new">新增訂單</a>
<c:forEach items="@{orders}" var="order">
  <form method="post" action="@{pageContext.request.contextPath}/order/1/approve"><button>核准</button></form>
  <form method="post" action="@{pageContext.request.contextPath}/order/1/pay"><input name="cardToken"><button>付款</button></form>
</c:forEach>`,
  );
}
