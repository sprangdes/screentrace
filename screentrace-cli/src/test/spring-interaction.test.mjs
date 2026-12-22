import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { after, before, test } from 'node:test';
import { fileURLToPath, pathToFileURL } from 'node:url';

// A small library application: what a person does on its pages must have the same visible result in
// the offline report (ADR 0192–0195). The target is only read; the report's browser is the test's.
const repo = fileURLToPath(new URL('../../../', import.meta.url));
const { chromium } = createRequire(path.join(repo, 'screentrace-capture/package.json'))('playwright');
const root = mkdtempSync(path.join(tmpdir(), 'screentrace-interaction-'));
const source = path.join(root, 'projects', 'library');
const file = (name, text) => {
  const target = path.join(source, name);
  mkdirSync(path.dirname(target), { recursive: true });
  writeFileSync(target, text.replaceAll('@{', '$' + '{'));
};
const java = (name, text) => file(`src/main/java/demo/${name}.java`, `package demo;\n${text}`);
const page = (name, text, script = '') =>
  file(
    `src/main/webapp/WEB-INF/jsp/${name}.jsp`,
    `<%@ page contentType="text/html; charset=UTF-8" pageEncoding="UTF-8" %>
<!DOCTYPE html><html><head><title>${name}</title>
<script>var contextPath = '@{pageContext.request.contextPath}';</script>
<script src="@{pageContext.request.contextPath}/js/jquery.min.js"></script>
${script && `<script src="@{pageContext.request.contextPath}/js/${script}.js"></script>`}
</head><body><h1>${name}</h1>${text}</body></html>`,
  );
let graph, browser, report;
const first = [],
  again = [];

before(async () => {
  file(
    'pom.xml',
    '<project><dependencies><dependency><groupId>org.springframework</groupId><artifactId>spring-webmvc</artifactId></dependency></dependencies></project>',
  );
  file(
    'src/main/webapp/WEB-INF/web.xml',
    `<web-app>
      <context-param><param-name>contextConfigLocation</param-name><param-value>/WEB-INF/security.xml</param-value></context-param>
      <filter><filter-name>springSecurityFilterChain</filter-name><filter-class>org.springframework.web.filter.DelegatingFilterProxy</filter-class></filter>
      <filter-mapping><filter-name>springSecurityFilterChain</filter-name><url-pattern>/*</url-pattern></filter-mapping>
      <servlet><servlet-name>spring</servlet-name><servlet-class>org.springframework.web.servlet.DispatcherServlet</servlet-class></servlet>
      <servlet-mapping><servlet-name>spring</servlet-name><url-pattern>/</url-pattern></servlet-mapping>
    </web-app>`,
  );
  file(
    'src/main/webapp/WEB-INF/security.xml',
    `<beans:beans xmlns="http://www.springframework.org/schema/security" xmlns:beans="http://www.springframework.org/schema/beans">
      <http use-expressions="true">
        <intercept-url pattern="/staff/login" access="permitAll"/>
        <intercept-url pattern="/staff/shelves/**" access="hasRole('ROLE_CHIEF')"/>
        <intercept-url pattern="/staff/**" access="hasAnyRole('ROLE_CLERK','ROLE_CHIEF')"/>
        <form-login login-page="/staff/login" login-processing-url="/check" default-target-url="/staff"
          authentication-failure-url="/staff/login?error=1"/>
        <logout logout-url="/staff/logout" logout-success-url="/staff/login?bye=1"/>
      </http>
    </beans:beans>`,
  );
  java('RuleException', 'public class RuleException extends RuntimeException { public RuleException(String m) { super(m); } }');
  java(
    'BaseController',
    `import java.util.*;
    public abstract class BaseController {
      protected Map<String,Object> ok(String message) {
        Map<String,Object> r = new HashMap<String,Object>();
        r.put("success", true); r.put("message", message); return r;
      }
      protected Map<String,Object> fail(String message) {
        Map<String,Object> r = new HashMap<String,Object>();
        r.put("success", false); r.put("message", message); return r;
      }
    }`,
  );
  java(
    'ReaderForm',
    `import org.hibernate.validator.constraints.NotBlank;
    public class ReaderForm {
      @NotBlank(message = "Enter the reader name.") private String name;
      public String getName() { return name; }
      public void setName(String v) { name = v; }
    }`,
  );
  java(
    'LoanForm',
    `public class LoanForm {
      private String medium = "BOOK";
      public String getMedium() { return medium; }
      public void setMedium(String v) { medium = v; }
    }`,
  );
  java(
    'Files',
    `import java.net.URLEncoder;
    import javax.servlet.http.HttpServletResponse;
    public final class Files {
      static void send(HttpServletResponse response, String name) throws java.io.IOException {
        response.setHeader("Content-Disposition", "attachment; filename*=UTF-8''" + URLEncoder.encode(name, "UTF-8"));
        response.getWriter().write("a,b");
      }
    }`,
  );
  java(
    'ShelfService',
    `import org.springframework.stereotype.Service;
    @Service public class ShelfService {
      public void rename(String id, String name) {
        if (name == null) throw new RuleException("The shelf name is missing.");
      }
    }`,
  );
  java(
    'ReaderController',
    `import javax.validation.Valid;
    import org.springframework.stereotype.Controller;
    import org.springframework.ui.Model;
    import org.springframework.validation.BindingResult;
    import org.springframework.web.bind.annotation.*;
    import org.springframework.web.servlet.mvc.support.RedirectAttributes;
    @Controller public class ReaderController {
      @RequestMapping(value = "/", method = RequestMethod.GET) public String home() { return "home"; }
      @RequestMapping(value = "/reader", method = RequestMethod.GET)
      public String reader(Model m) { m.addAttribute("form", new ReaderForm()); return "reader"; }
      @RequestMapping(value = "/reader", method = RequestMethod.POST)
      public String save(@Valid @ModelAttribute("form") ReaderForm form, BindingResult errors, RedirectAttributes flash) {
        if (errors.hasErrors()) return "reader";
        flash.addFlashAttribute("notice", "Reader saved.");
        return "redirect:/";
      }
      @RequestMapping(value = "/return", method = RequestMethod.GET) public String giveBack() { return "giveback"; }
      @RequestMapping(value = "/return", method = RequestMethod.POST)
      public String gaveBack(RedirectAttributes flash) {
        flash.addFlashAttribute("notice", "Book returned.");
        return "redirect:/";
      }
      @RequestMapping(value = "/loan", method = RequestMethod.GET)
      public String loan(@RequestParam(value = "kind", defaultValue = "BOOK") String kind, Model m) {
        LoanForm loan = new LoanForm();
        if ("DISC".equals(kind)) loan.setMedium(kind);
        m.addAttribute("loan", loan);
        return "loan";
      }
      @RequestMapping(value = "/export", method = RequestMethod.GET)
      public void export(javax.servlet.http.HttpServletResponse response) throws java.io.IOException {
        Files.send(response, "readers.csv");
      }
      @RequestMapping(value = "/picker", method = RequestMethod.GET) public String picker() { return "picker"; }
    }`,
  );
  java(
    'StaffController',
    `import java.util.*;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.stereotype.Controller;
    import org.springframework.ui.Model;
    import org.springframework.web.bind.annotation.*;
    @Controller public class StaffController extends BaseController {
      @Autowired private ShelfService shelfService;
      @RequestMapping(value = "/staff/login", method = RequestMethod.GET)
      public String login(@RequestParam(value = "error", required = false) String error,
          @RequestParam(value = "bye", required = false) String bye, Model m) {
        if (error != null) m.addAttribute("error", "Wrong name or password.");
        if (bye != null) m.addAttribute("notice", "Signed out.");
        return "login";
      }
      @RequestMapping(value = "/staff", method = RequestMethod.GET) public String staff() { return "staff"; }
      @RequestMapping(value = "/staff/shelves", method = RequestMethod.GET)
      public String shelves(Model m) { m.addAttribute("shelves", new ArrayList<Object>()); return "shelves"; }
      @RequestMapping(value = "/staff/shelves/{id}", method = RequestMethod.POST)
      @ResponseBody public Map<String,Object> rename(@PathVariable("id") String id, @RequestParam("name") String name) {
        try { shelfService.rename(id, name); return ok("Shelf renamed."); }
        catch (RuleException e) { return fail(e.getMessage()); }
      }
    }`,
  );
  java(
    'BookService',
    `import org.springframework.stereotype.Service;
    @Service public class BookService {
      public void retire(String code) {
        if (code == null) refuse("The book code is missing.");
        if (code.length() < 3) refuse("The book code is too short.");
        if (code.startsWith("A")) refuse("Archive books stay.");
        if (code.startsWith("B")) refuse("Borrowed books stay.");
        if (code.startsWith("C")) refuse("Counted books stay.");
        if (code.startsWith("D")) refuse("Donated books stay.");
        if (code.startsWith("E")) refuse("Exhibited books stay.");
        if (code.startsWith("F")) refuse("Fragile books stay.");
      }
      private void refuse(String reason) { throw new RuleException(reason); }
    }`,
  );
  java(
    'BookController',
    `import java.util.*;
    import org.springframework.beans.factory.annotation.Autowired;
    import org.springframework.stereotype.Controller;
    import org.springframework.ui.Model;
    import org.springframework.web.bind.annotation.*;
    import org.springframework.web.servlet.mvc.support.RedirectAttributes;
    @Controller public class BookController {
      @Autowired private BookService bookService;
      @RequestMapping(value = "/staff/books", method = RequestMethod.GET)
      public String books(@RequestParam(value = "title", required = false) String title, Model m) {
        m.addAttribute("title", title); m.addAttribute("books", new ArrayList<Object>()); return "books";
      }
      @RequestMapping(value = "/staff/books/retire", method = RequestMethod.POST)
      public String retire(@RequestParam("code") String code, RedirectAttributes flash) {
        bookService.retire(code);
        flash.addFlashAttribute("notice", "Book retired.");
        return "redirect:/";
      }
    }`,
  );
  java(
    'ProblemAdvice',
    `import org.springframework.ui.Model;
    import org.springframework.web.bind.annotation.*;
    import org.springframework.web.servlet.ModelAndView;
    @ControllerAdvice public class ProblemAdvice {
      @ExceptionHandler(RuleException.class)
      public ModelAndView refused(RuleException e) {
        ModelAndView view = new ModelAndView("problem");
        view.addObject("reason", e.getMessage());
        return view;
      }
    }`,
  );
  file('src/main/webapp/js/jquery.min.js', '/* jQuery v1.12.4 */');
  file(
    'src/main/webapp/js/home.js',
    `$(function () {
      $('#more').click(function () { $('#details').toggle(); });
      $('#pick').click(function () { window.open(contextPath + '/picker', 'picker', 'width=400'); });
    });
    function picked(code) { $('#code').val(code); }
    function addRow() { $('#rows').append($('#rowTemplate').html()); }
    function removeRow(button) { $(button).closest('.row').remove(); }`,
  );
  file(
    'src/main/webapp/js/reader.js',
    `function checkReader() {
      if (!/^[A-Z]{2}[0-9]{3}$/.test($('#card').val())) { alert('Card must look like AB123.'); return false; }
      return true;
    }`,
  );
  file(
    'src/main/webapp/js/shelves.js',
    `function renameShelf(id) {
      if (!confirm('Rename this shelf?')) return;
      $.ajax({ url: contextPath + '/staff/shelves/' + id, type: 'POST', data: { name: $('#shelfName').val() }, dataType: 'json',
        success: function (result) { $('#result').text(result.message); },
        error: function () { alert('The server did not answer.'); } });
    }`,
  );
  page(
    'home',
    `<c:if test="@{not empty notice}"><p class="notice"><c:out value="@{notice}"/></p></c:if>
    <a href="<c:url value='/reader'/>">new reader</a> <a href="<c:url value='/return'/>">return book</a>
    <a href="<c:url value='/loan?kind=DISC'/>">borrow a disc</a> <a href="<c:url value='/export'/>">export readers</a>
    <button type="button" id="more">more</button><p id="details" style="display:none">Opening hours</p>
    <button type="button" id="pick">pick code</button><input id="code">
    <button type="button" onclick="addRow()">add row</button><div id="rows"></div>
    <script type="text/template" id="rowTemplate"><div class="row"><input name="title"><button type="button" onclick="removeRow(this)">drop</button></div></script>`,
    'home',
  );
  page('picker', `<button type="button" onclick="window.opener.picked('QX7'); window.close();">choose QX7</button>`);
  page(
    'reader',
    `<form:form modelAttribute="form" method="post" action="@{pageContext.request.contextPath}/reader" onsubmit="return checkReader()" cssClass="wide">
      <input id="card" name="card"><form:input path="name" id="name" required="required"/><form:errors path="name" cssClass="wrong"/>
      <button>save reader</button></form:form>`,
    'reader',
  );
  page(
    'loan',
    `<p id="medium">@{loan.medium eq 'BOOK' ? 'Paper book' : 'Audio disc'}</p>
    <c:url var="other" value="/loan"><c:param name="kind" value="@{loan.medium eq 'BOOK' ? 'DISC' : 'BOOK'}"/></c:url>
    <a href="<c:out value='@{other}'/>">switch to @{loan.medium eq 'BOOK' ? 'disc' : 'book'}</a>`,
  );
  page(
    'giveback',
    `<form method="post" action="<c:url value='/return'/>"><textarea name="note" id="note" required></textarea><button>give back</button></form>`,
  );
  page(
    'login',
    `<c:if test="@{not empty error}"><p class="wrong"><c:out value="@{error}"/></p></c:if>
    <c:if test="@{not empty notice}"><p class="notice"><c:out value="@{notice}"/></p></c:if>
    <form method="post" action="<c:url value='/check'/>"><input name="j_username"><input type="password" name="j_password"><button>sign in</button></form>`,
  );
  page(
    'staff',
    `<sec:authorize access="hasRole('ROLE_CHIEF')"><a href="<c:url value='/staff/shelves'/>">shelves</a></sec:authorize>
    <p>All staff</p><a href="<c:url value='/staff/logout'/>">sign out</a>`,
  );
  page(
    'shelves',
    `<input id="shelfName"><p id="result"></p><table><tbody>
    <c:forEach items="@{shelves}" var="s"><tr><td><c:out value="@{s.name}"/></td>
      <td><button type="button" onclick="renameShelf('@{s.id}')">rename</button> <button type="button">@{s.open ? 'close' : 'open'}</button></td></tr></c:forEach>
    </tbody></table>`,
    'shelves',
  );
  page('problem', `<p id="reason"><c:out value="@{reason}"/></p>`);
  page(
    'books',
    `<form method="get" action="<c:url value='/staff/books'/>"><input id="title" name="title" value="<c:out value='@{title}'/>">
      <select id="genre" name="genre"><option value="">any</option><option value="A" @{genre eq 'A' ? 'selected' : ''}>art</option><option value="B" @{genre eq 'B' ? 'selected' : ''}>biology</option></select><button>find</button></form>
    <table><tbody><c:forEach items="@{books}" var="b"><tr id="book-@{b.shelf_code}"><td class="shelf"><c:out value="@{b.shelf_code}"/></td>
      <td class="keeper">@{empty b.keeper_name ? 'nobody' : b.keeper_name}</td><td class="fee">@{b.lateFee}</td></tr></c:forEach></tbody></table>
    <form method="post" action="<c:url value='/staff/books/retire'/>"><input name="code"><button>retire book</button></form>`,
  );
  mkdirSync(path.join(root, '.screentrace'), { recursive: true });
  const output = path.join(root, 'out');
  writeFileSync(
    path.join(root, '.screentrace', 'config.json'),
    JSON.stringify({ projectRoot: path.dirname(source), outputRoot: output }),
  );
  const analyze = () => spawnSync(
    'java',
    [
      '-Duser.home=' + root,
      '-Dscreentrace.home=' + repo,
      '-Dscreentrace.js.module=' + path.join(repo, 'screentrace-js/cli.mjs'),
      '-jar',
      path.join(repo, 'screentrace-cli/target/screentrace-cli-0.1.0-SNAPSHOT.jar'),
      'analyze',
      source,
    ],
    { cwd: repo, encoding: 'utf8', timeout: 90_000 },
  );
  const read = () => readFileSync(path.join(output, 'library/application-graph.json'), 'utf8');
  for (const text of [first, again]) {
    const run = analyze();
    assert.equal(run.status, 0, run.error?.message || run.stderr);
    text.push(read());
  }
  graph = JSON.parse(again[0]);
  report = pathToFileURL(path.join(output, 'library/report/screentrace-report.html')).href;
  browser = await chromium.launch();
});
after(async () => {
  await browser?.close();
  if (!process.env.KEEP) rmSync(root, { recursive: true, force: true });
});

const screen = (name) => {
  const node = graph.nodes.find((n) => n.type === 'SCREEN' && n.name === name);
  assert.ok(node, 'Expected SCREEN ' + name);
  return node;
};
/** Opens the report on one page of the application, as a person reviewing it would. */
const open = async (name) => {
  const tab = await browser.newPage({ viewport: { width: 1500, height: 950 } });
  tab.setDefaultTimeout(3000);
  await tab.goto(report);
  await tab
    .locator('button', { hasText: /^審查$/ })
    .first()
    .click();
  await tab.locator(`[data-screen-list="${screen(name).id}"]`).first().click();
  const at = async (title) => tab.frameLocator('iframe').first().locator('h1', { hasText: title }).waitFor();
  await at(name);
  return { tab, at, app: tab.frameLocator('iframe').first(), status: tab.locator('.prototype-status').first() };
};
const press = (app, name) => app.getByRole('button', { name, exact: true }).first().click();

test('the same source gives the same graph', () => assert.equal(again[0], first[0]));

test('page scripts change the page as written', async () => {
  const { app } = await open('home');
  // Messages wait for the outcome that sets them.
  await app.locator('.notice').waitFor({ state: 'hidden' });
  await app.locator('#details').waitFor({ state: 'hidden' });
  await press(app, 'more');
  await app.locator('#details').waitFor({ state: 'visible' });
  await press(app, 'more');
  await app.locator('#details').waitFor({ state: 'hidden' });
});

test('rows copied from a template keep their own buttons', async () => {
  const { app } = await open('home');
  await press(app, 'add row');
  await press(app, 'add row');
  assert.equal(await app.locator('#rows .row').count(), 2);
  await press(app, 'drop');
  assert.equal(await app.locator('#rows .row').count(), 1);
});

test('a window the page opens can hand a value back', async () => {
  const { app, tab } = await open('home');
  await press(app, 'pick code');
  await tab.frameLocator('iframe[data-popup]').getByRole('button', { name: 'choose QX7' }).click();
  await tab.locator('iframe[data-popup]').waitFor({ state: 'detached' });
  assert.equal(await app.locator('#code').inputValue(), 'QX7');
});

test('a form check stops with its own message, then the request goes on', async () => {
  const { app, at, status, tab } = await open('reader');
  assert.equal(await app.locator('form.wide').count(), 1);
  await press(app, 'save reader');
  await app.getByText('Card must look like AB123.').waitFor();
  await app.locator('.simulation-modal button').first().click();
  await app.locator('#card').fill('AB123');
  await press(app, 'save reader');
  await at('home');
  assert.equal(await app.locator('.notice').innerText(), 'Reader saved.');
  // The server's own rejection stays one click away, beside its field.
  await status.locator('[data-outcome]', { hasText: 'Enter the reader name.' }).click();
  await at('reader');
  assert.equal(await app.locator('.wrong').innerText(), 'Enter the reader name.');
  await tab.close();
});

test("a link's parameters decide what the next page says", async () => {
  const { app, at } = await open('home');
  await app.getByText('borrow a disc').click();
  await at('loan');
  assert.equal(await app.locator('#medium').innerText(), 'Audio disc');
  await app.getByText('switch to book').click();
  await app.locator('#medium', { hasText: 'Paper book' }).waitFor();
  await app.getByText('switch to disc').click();
  await app.locator('#medium', { hasText: 'Audio disc' }).waitFor();
});

test('a file the browser saves leaves the page where it is', async () => {
  const { app, at, status } = await open('home');
  await app.getByText('export readers').click();
  await status.getByText('下載檔案：readers.csv').waitFor();
  await at('home');
});

test('a blank required field stops the form as a browser does', async () => {
  const { app, at, status } = await open('giveback');
  await press(app, 'give back');
  await status.getByText('請填寫必填欄位').waitFor();
  await at('giveback');
  await app.locator('#note').fill('fine');
  await press(app, 'give back');
  await at('home');
  assert.equal(await app.locator('.notice').innerText(), 'Book returned.');
});

test('sign-in shows both of its results', async () => {
  const { app, at, status } = await open('login');
  await press(app, 'sign in');
  await at('staff');
  await status.locator('[data-outcome]', { hasText: 'Wrong name or password.' }).click();
  await at('login');
  assert.equal(await app.locator('.wrong').innerText(), 'Wrong name or password.');
});

test('a page is shown as one role sees it', async () => {
  assert.ok(JSON.parse(screen('staff').attributes.securityAccess).some((a) => a.includes('ROLE_CLERK')));
  const { app, tab } = await open('staff');
  const role = tab.locator('select[data-preview-role]').first();
  await role.selectOption({ label: 'ROLE_CLERK' });
  await app.getByText('shelves', { exact: true }).waitFor({ state: 'hidden' });
  await app.getByText('All staff').waitFor();
  await role.selectOption({ label: 'ROLE_CHIEF' });
  await app.getByText('shelves', { exact: true }).waitFor({ state: 'visible' });
});

test('a call shows the message its response carries, and the one it fails with', async () => {
  const { app, status } = await open('shelves');
  await press(app, 'rename');
  await app.getByText('Rename this shelf?').waitFor();
  await app.locator('.simulation-confirm-accept').click();
  await app.locator('#result', { hasText: 'Shelf renamed.' }).waitFor();
  await status.locator('[data-outcome]', { hasText: 'The shelf name is missing.' }).click();
  await app.locator('#result', { hasText: 'The shelf name is missing.' }).waitFor();
  // Rows whose action depends on their own data show both sides.
  await app.getByRole('button', { name: 'close', exact: true }).waitFor();
  await app.getByRole('button', { name: 'open', exact: true }).waitFor();
});

test('a list opens unsearched and names its sample values by property', async () => {
  const { app } = await open('books');
  assert.equal(await app.locator('#title').inputValue(), '');
  assert.equal(await app.locator('#genre').inputValue(), '');
  assert.equal(await app.locator('.shelf').first().innerText(), 'ShelfCode');
  assert.equal(await app.locator('.keeper').first().innerText(), 'KeeperName');
  assert.equal(await app.locator('.fee').first().innerText(), '1,000');
  assert.equal(await app.locator('#book-ShelfCode').count(), 1);
});

test('a rule broken deep in a service reaches the shared error page', async () => {
  const { app, at, status } = await open('books');
  await press(app, 'retire book');
  await at('home');
  assert.equal(await app.locator('.notice').innerText(), 'Book retired.');
  // Eight refusals: some wait behind a summary, all can be chosen.
  assert.ok((await status.locator('.outcome-more [data-outcome]').count()) > 1);
  await status.locator('.outcome-more summary').click();
  await status.locator('[data-outcome]', { hasText: 'Fragile books stay.' }).click();
  await at('problem');
  assert.equal(await app.locator('#reason').innerText(), 'Fragile books stay.');
});

test('the report never runs target scripts', async () => {
  const { tab } = await open('home');
  assert.equal(await tab.locator('iframe').first().getAttribute('sandbox'), 'allow-same-origin');
  assert.equal(await tab.frameLocator('iframe').first().locator('script').count(), 0);
});
