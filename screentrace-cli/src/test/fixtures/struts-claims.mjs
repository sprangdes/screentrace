/**
 * A made-up claims application on Struts 1: actions and JSP scriptlets over plain JDBC, iBATIS,
 * Hibernate mappings and stored procedures; Axis 1 stubs, dynamic calls, SAAJ, a request template
 * and a form post to another server.
 */
export const secrets = ['Legacy#Pw1', 'legacy_login'];

export default function (file) {
  const java = (name, text) =>
    file('src/' + name.replaceAll('.', '/') + '.java', 'package ' + name.replace(/\.\w+$/, '') + ';\n' + text);
  file(
    'WebContent/WEB-INF/web.xml',
    `<web-app>
  <servlet><servlet-name>action</servlet-name><servlet-class>org.apache.struts.action.ActionServlet</servlet-class>
    <init-param><param-name>config</param-name><param-value>/WEB-INF/struts-config.xml</param-value></init-param></servlet>
  <servlet-mapping><servlet-name>action</servlet-name><url-pattern>*.do</url-pattern></servlet-mapping>
  <resource-ref><res-ref-name>jdbc/ClaimDS</res-ref-name><res-type>javax.sql.DataSource</res-type></resource-ref>
</web-app>`,
  );
  file(
    'WebContent/WEB-INF/struts-config.xml',
    `<struts-config>
  <form-beans><form-bean name="claimForm" type="claims.web.ClaimForm"/></form-beans>
  <action-mappings>
    <action path="/claim/list" type="claims.web.ClaimListAction"><forward name="success" path="/WEB-INF/jsp/list.jsp"/></action>
    <action path="/claim/save" type="claims.web.ClaimSaveAction" name="claimForm" roles="adjuster,manager" validate="true" input="/WEB-INF/jsp/edit.jsp"><forward name="success" path="/WEB-INF/jsp/list.jsp"/></action>
    <action path="/claim/edit" forward="/WEB-INF/jsp/edit.jsp"/>
  </action-mappings>
  <message-resources parameter="ApplicationResources"/>
  <plug-in className="org.apache.struts.validator.ValidatorPlugIn">
    <set-property property="pathnames" value="/WEB-INF/validator-rules.xml,/WEB-INF/validation.xml"/>
  </plug-in>
</struts-config>`,
  );
  file(
    'src/ApplicationResources.properties',
    'errors.required={0}必須填寫\nerrors.maxlength={0}不可超過 {1} 個字\nclaim.no=案件編號\nclaim.closed=案件已結案，不可修改\n',
  );
  file(
    'WebContent/WEB-INF/validator-rules.xml',
    `<form-validation><global>
  <validator name="required" classname="org.apache.struts.validator.FieldChecks" method="validateRequired" msg="errors.required"/>
  <validator name="maxlength" classname="org.apache.struts.validator.FieldChecks" method="validateMaxLength" msg="errors.maxlength"/>
</global></form-validation>`,
  );
  file(
    'WebContent/WEB-INF/validation.xml',
    `<form-validation><formset><form name="claimForm">
  <field property="claimNo" depends="required,maxlength">
    <arg position="0" key="claim.no"/>
    <arg position="1" name="maxlength" key="@{var:maxlength}" resource="false"/>
    <var><var-name>maxlength</var-name><var-value>12</var-value></var>
  </field>
</form></formset></form-validation>`,
  );
  file(
    'WebContent/WEB-INF/jsp/list.jsp',
    `<%@ page import="java.sql.*, claims.dao.Db" %>
<h1>理賠案件</h1><a href="<%= request.getContextPath() %>/claim/edit.do">新增</a>
<%
  Connection con = Db.open();
  PreparedStatement ps = con.prepareStatement("SELECT BRANCH_NAME FROM BRANCH WHERE BRANCH_NO = ?");
  ps.setString(1, request.getParameter("branch"));
  ResultSet rs = ps.executeQuery();
  while (rs.next()) { %><p><%= rs.getString("BRANCH_NAME") %></p><% } %>`,
  );
  file(
    'WebContent/WEB-INF/jsp/edit.jsp',
    `<%@ taglib uri="http://struts.apache.org/tags-html" prefix="html" %>
<h1>編輯案件</h1><html:form action="/claim/save"><html:text property="claimNo"/><html:text property="amount"/><html:submit value="儲存"/></html:form>`,
  );
  java(
    'claims.web.ClaimForm',
    `public class ClaimForm extends org.apache.struts.action.ActionForm {
  private String claimNo; private String amount;
  public String getClaimNo() { return claimNo; } public void setClaimNo(String v) { claimNo = v; }
  public String getAmount() { return amount; } public void setAmount(String v) { amount = v; }
}`,
  );
  java(
    'claims.web.ClaimListAction',
    `import javax.servlet.http.*;
import org.apache.struts.action.*;
public class ClaimListAction extends Action {
  public ActionForward execute(ActionMapping mapping, ActionForm form, HttpServletRequest request, HttpServletResponse response) throws Exception {
    request.setAttribute("claims", new claims.dao.ClaimDao().list(request.getParameter("status")));
    request.setAttribute("rates", claims.ws.RateFacade.rate("TWD"));
    request.setAttribute("customer", claims.ws.CustomerQuery.find(request.getParameter("customer")));
    return mapping.findForward("success");
  }
}`,
  );
  java(
    'claims.web.ClaimSaveAction',
    `import javax.servlet.http.*;
import org.apache.struts.action.*;
public class ClaimSaveAction extends Action {
  private claims.dao.ClaimDao dao = new claims.dao.ClaimDao();
  public ActionForward execute(ActionMapping mapping, ActionForm form, HttpServletRequest request, HttpServletResponse response) throws Exception {
    ClaimForm claim = (ClaimForm) form;
    if (dao.closed(claim.getClaimNo()) && !request.isUserInRole("manager")) {
      ActionErrors errors = new ActionErrors();
      errors.add("claimNo", new ActionMessage("claim.closed"));
      saveErrors(request, errors);
      return mapping.getInputForward();
    }
    dao.save(claim.getClaimNo(), claim.getAmount());
    dao.close(claim.getClaimNo());
    new claims.dao.HistoryDao().add(claim.getClaimNo());
    new claims.ws.PolicyClient().check(claim.getClaimNo());
    claims.ws.SmsClient.send("0900", "ok");
    claims.ws.ScoreClient.score(claim.getClaimNo());
    return mapping.findForward("success");
  }
}`,
  );
  java(
    'claims.dao.Db',
    `import java.sql.*;
import javax.naming.InitialContext;
import javax.sql.DataSource;
public class Db {
  public static Connection open() throws Exception {
    return ((DataSource) new InitialContext().lookup("java:comp/env/jdbc/ClaimDS")).getConnection();
  }
  static int run(String sql, Object[] values) throws Exception {
    PreparedStatement ps = open().prepareStatement(sql);
    return ps.executeUpdate();
  }
}`,
  );
  java(
    'claims.dao.ClaimDao',
    `import java.sql.*;
import java.util.*;
public class ClaimDao {
  public List list(String status) throws Exception {
    String sql = "select c.claim_no, c.claim_amt, p.holder_name as holder from claim c, policy p"
        + " where c.policy_no = p.policy_no(+)";
    if (status != null && status.length() > 0) sql += " and c.status = '" + status + "'";
    Statement st = Db.open().createStatement();
    ResultSet rs = st.executeQuery(sql + " order by c.claim_no");
    List result = new ArrayList();
    while (rs.next()) result.add(new Object[] { rs.getString("claim_no"), rs.getBigDecimal("claim_amt"), rs.getString("holder") });
    return result;
  }
  public void save(String claimNo, String amount) throws Exception {
    Db.run("update claim set claim_amt = ?, update_time = sysdate where claim_no = ?", new Object[] { amount, claimNo });
  }
  public boolean closed(String claimNo) throws Exception {
    PreparedStatement ps = Db.open().prepareStatement("select status from claim where claim_no = ?");
    ps.setString(1, claimNo);
    ResultSet rs = ps.executeQuery();
    return rs.next() && "C".equals(rs.getString("status"));
  }
  public void close(String claimNo) throws Exception {
    CallableStatement cs = Db.open().prepareCall("{ ? = call PKG_CLAIM.CLOSE_CLAIM(?) }");
    cs.setString(2, claimNo);
    cs.execute();
  }
}`,
  );
  java(
    'claims.dao.HistoryDao',
    `import com.ibatis.sqlmap.client.SqlMapClient;
import org.hibernate.Session;
public class HistoryDao {
  private SqlMapClient sqlMap; private Session session;
  public void add(String claimNo) throws Exception {
    sqlMap.insert("History.add", claimNo);
    session.createQuery("from Claimant c where c.claim.claimNo = :no and c.active = true").list();
  }
}`,
  );
  file(
    'src/sqlmap/History.xml',
    `<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE sqlMap PUBLIC "-//ibatis.apache.org//DTD SQL Map 2.0//EN" "http://ibatis.apache.org/dtd/sql-map-2.dtd">
<sqlMap namespace="History">
  <insert id="add" parameterClass="string">insert into claim_history (claim_no, act_time) values (#value#, sysdate)</insert>
</sqlMap>`,
  );
  file(
    'src/claims/dao/Claimant.hbm.xml',
    `<?xml version="1.0"?>
<!DOCTYPE hibernate-mapping PUBLIC "-//Hibernate/Hibernate Mapping DTD 3.0//EN" "http://hibernate.sourceforge.net/hibernate-mapping-3.0.dtd">
<hibernate-mapping package="claims.dao">
  <class name="Claimant" table="CLAIMANT">
    <id name="id" column="CLAIMANT_ID" type="long"/>
    <property name="name" column="CLAIMANT_NAME" type="string" length="40" not-null="true"/>
    <property name="active" column="ACTIVE_YN" type="yes_no"/>
    <many-to-one name="claim" column="CLAIM_NO" class="ClaimEntity"/>
  </class>
  <class name="ClaimEntity" table="CLAIM"><id name="claimNo" column="CLAIM_NO" type="string"/></class>
</hibernate-mapping>`,
  );
  java('claims.dao.Claimant', `public class Claimant { private long id; private String name; private boolean active; private ClaimEntity claim; }`);
  java('claims.dao.ClaimEntity', `public class ClaimEntity { private String claimNo; }`);

  // ---- other servers
  java(
    'claims.ws.PolicyClient',
    `import policy.stub.*;
public class PolicyClient {
  public String check(String claimNo) throws Exception {
    PolicyServiceLocator locator = new PolicyServiceLocator();
    PolicyPortType port = locator.getPolicyPort(new java.net.URL(java.util.ResourceBundle.getBundle("ws").getString("policy.url")));
    PolicyInfo info = port.queryPolicy(claimNo, 1);
    return info.getHolder();
  }
}`,
  );
  file('src/ws.properties', 'policy.url=http://policy.example.test/services/PolicyPort\nrate.url=http://rate.example.test/RateService\nsms.password=Legacy#Pw1\n');
  java(
    'policy.stub.PolicyPortType',
    `public interface PolicyPortType extends java.rmi.Remote {
  policy.stub.PolicyInfo queryPolicy(java.lang.String in0, int in1) throws java.rmi.RemoteException;
}`,
  );
  java(
    'policy.stub.PolicyPortBindingStub',
    `public class PolicyPortBindingStub extends org.apache.axis.client.Stub implements policy.stub.PolicyPortType {
  static org.apache.axis.description.OperationDesc[] _operations;
  private static void _initOperationDesc1() {
    org.apache.axis.description.OperationDesc oper;
    org.apache.axis.description.ParameterDesc param;
    oper = new org.apache.axis.description.OperationDesc();
    oper.setName("queryPolicy");
    param = new org.apache.axis.description.ParameterDesc(new javax.xml.namespace.QName("", "policyNo"), org.apache.axis.description.ParameterDesc.IN, new javax.xml.namespace.QName("http://www.w3.org/2001/XMLSchema", "string"), java.lang.String.class, false, false);
    oper.addParameter(param);
    param = new org.apache.axis.description.ParameterDesc(new javax.xml.namespace.QName("", "version"), org.apache.axis.description.ParameterDesc.IN, new javax.xml.namespace.QName("http://www.w3.org/2001/XMLSchema", "int"), int.class, false, false);
    oper.addParameter(param);
    oper.setReturnQName(new javax.xml.namespace.QName("", "queryPolicyReturn"));
  }
  public policy.stub.PolicyInfo queryPolicy(java.lang.String in0, int in1) throws java.rmi.RemoteException {
    org.apache.axis.client.Call _call = createCall();
    _call.setOperation(_operations[0]);
    _call.setSOAPActionURI("urn:queryPolicy");
    _call.setOperationName(new javax.xml.namespace.QName("http://policy.example.test/ws", "queryPolicy"));
    java.lang.Object _resp = _call.invoke(new java.lang.Object[] {in0, new java.lang.Integer(in1)});
    return (policy.stub.PolicyInfo) _resp;
  }
}`,
  );
  java(
    'policy.stub.PolicyServiceLocator',
    `public class PolicyServiceLocator extends org.apache.axis.client.Service {
  private java.lang.String PolicyPort_address = "http://dev.policy.example.test/services/PolicyPort";
  public policy.stub.PolicyPortType getPolicyPort(java.net.URL portAddress) { return new policy.stub.PolicyPortBindingStub(); }
  public javax.xml.namespace.QName getServiceName() { return new javax.xml.namespace.QName("http://policy.example.test/ws", "PolicyService"); }
}`,
  );
  java(
    'policy.stub.PolicyInfo',
    `public class PolicyInfo implements java.io.Serializable {
  private java.lang.String holder; private java.util.Calendar startDate; private policy.stub.Coverage[] coverages;
  public java.lang.String getHolder() { return holder; }
  static {
    org.apache.axis.description.ElementDesc elemField = new org.apache.axis.description.ElementDesc();
    elemField.setFieldName("holder");
    elemField.setXmlName(new javax.xml.namespace.QName("", "HOLDER_NAME"));
  }
}`,
  );
  java('policy.stub.Coverage', `public class Coverage { private String code; private double sum; }`);
  java(
    'claims.ws.RateFacade',
    `import org.apache.axis.client.Call;
import org.apache.axis.client.Service;
import org.apache.axis.encoding.XMLType;
import javax.xml.namespace.QName;
import javax.xml.rpc.ParameterMode;
public class RateFacade {
  static java.util.ResourceBundle WS = java.util.ResourceBundle.getBundle("ws");
  public static String rate(String currency) throws Exception {
    Call call = (Call) new Service().createCall();
    call.setTargetEndpointAddress(new java.net.URL(WS.getString("rate.url")));
    call.setOperationName(new QName("http://rate.example.test/", "getRate"));
    call.addParameter("currency", XMLType.XSD_STRING, ParameterMode.IN);
    call.addParameter("date", XMLType.XSD_DATE, ParameterMode.IN);
    call.setReturnType(XMLType.XSD_DECIMAL);
    return String.valueOf(call.invoke(new Object[] { currency, new java.util.Date() }));
  }
}`,
  );
  java(
    'claims.ws.CustomerQuery',
    `import java.io.*;
import org.apache.commons.httpclient.HttpClient;
import org.apache.commons.httpclient.methods.*;
import org.dom4j.*;
public class CustomerQuery {
  public static String find(String id) throws Exception {
    String xml = Files.read("/template/customer-request.xml").replaceAll("#ID#", id);
    PostMethod post = new PostMethod("http://crm.example.test/soap/Customer");
    post.setRequestHeader("SOAPAction", "findCustomer");
    post.setRequestEntity(new StringRequestEntity(xml, "text/xml", "UTF-8"));
    new HttpClient().executeMethod(post);
    Document document = DocumentHelper.parseText(post.getResponseBodyAsString());
    return document.selectSingleNode("//Customer/Name").getText() + document.selectSingleNode("//Customer/Address/City").getText();
  }
}`,
  );
  file(
    'src/template/customer-request.xml',
    `<soap:Envelope xmlns:soap="http://schemas.xmlsoap.org/soap/envelope/"><soap:Body>
<findCustomer xmlns="http://crm.example.test/"><customerId>#ID#</customerId><scope>FULL</scope></findCustomer>
</soap:Body></soap:Envelope>`,
  );
  java(
    'claims.ws.SmsClient',
    `import java.util.*;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.client.entity.UrlEncodedFormEntity;
import org.apache.http.message.BasicNameValuePair;
public class SmsClient {
  public static void send(String phone, String text) throws Exception {
    HttpPost post = new HttpPost("https://sms.example.test/api/send");
    List form = new ArrayList();
    form.add(new BasicNameValuePair("username", "legacy_login"));
    form.add(new BasicNameValuePair("password", "Legacy#Pw1"));
    form.add(new BasicNameValuePair("to", phone));
    form.add(new BasicNameValuePair("text", text));
    post.setEntity(new UrlEncodedFormEntity(form));
    org.apache.http.impl.client.HttpClients.createDefault().execute(post);
  }
}`,
  );
  java(
    'claims.ws.ScoreClient',
    `import javax.xml.soap.*;
public class ScoreClient {
  public static void score(String claimNo) throws Exception {
    SOAPMessage message = MessageFactory.newInstance().createMessage();
    SOAPBody body = message.getSOAPBody();
    SOAPElement request = body.addChildElement("ScoreRequest", "s", "http://score.example.test/");
    request.addChildElement("claimNo").addTextNode(claimNo);
    SOAPElement detail = request.addChildElement("detail");
    detail.addChildElement("model").addTextNode("V2");
    SOAPConnection connection = SOAPConnectionFactory.newInstance().createConnection();
    SOAPMessage reply = connection.call(message, System.getProperty("score.url"));
    String score = reply.getSOAPBody().getElementsByTagName("score").item(0).getTextContent();
  }
}`,
  );
}
