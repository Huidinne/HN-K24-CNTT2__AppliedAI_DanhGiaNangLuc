package vn.rikkei.libra;

import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import vn.rikkei.libra.book.BookRepository;
import vn.rikkei.libra.loan.Loan;
import vn.rikkei.libra.loan.LoanRepository;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class LibraryBugFixAndLoanFeatureTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private LoanRepository loanRepository;

    @Autowired
    private BookRepository bookRepository;

    @Test
    void searchKeywordMatchesTitleAndAuthorCaseInsensitively() throws Exception {
        mvc.perform(get("/api/books").param("keyword", "holmes"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(1)))
                .andExpect(jsonPath("$.content[0].title").value("Sherlock Holmes Toàn Tập"));

        mvc.perform(get("/api/books").param("keyword", "hawking"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(2)))
                .andExpect(jsonPath("$.content[0].author").value("Stephen Hawking"));
    }

    @Test
    void borrowSetsDueDateTo14DaysAndReturnIncreasesAvailableCopies() throws Exception {
        LocalDate today = LocalDate.now();
        mvc.perform(post("/api/loans")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"bookId\":1,\"readerEmail\":\"New.User@Example.com\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.borrowedAt").value(today.toString()))
                .andExpect(jsonPath("$.dueDate").value(today.plusDays(14).toString()))
                .andExpect(jsonPath("$.readerEmail").value("new.user@example.com"));

        mvc.perform(get("/api/books/1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.availableCopies").value(2));

        mvc.perform(post("/api/loans/1/return"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.returnedAt").value(today.toString()));

        mvc.perform(get("/api/books/1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.availableCopies").value(3));
    }

    @Test
    void renewAllowsUpToTwoTimesIncludingDueTodayAndEnforcesBusinessErrors() throws Exception {
        LocalDate today = LocalDate.now();
        Loan activeLoan = loanRepository.findById(1L).orElseThrow();
        LocalDate originalDueDate = activeLoan.getDueDate();

        mvc.perform(post("/api/loans/1/renew"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dueDate").value(originalDueDate.plusDays(7).toString()))
                .andExpect(jsonPath("$.renewCount").value(1));

        mvc.perform(post("/api/loans/1/renew"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dueDate").value(originalDueDate.plusDays(14).toString()))
                .andExpect(jsonPath("$.renewCount").value(2));

        mvc.perform(post("/api/loans/1/renew"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("RENEW_LIMIT"));

        Loan dueTodayLoan = new Loan();
        dueTodayLoan.setBook(bookRepository.findById(3L).orElseThrow());
        dueTodayLoan.setReaderEmail("due.today@example.com");
        dueTodayLoan.setBorrowedAt(today.minusDays(14));
        dueTodayLoan.setDueDate(today);
        dueTodayLoan.setRenewCount(0);
        dueTodayLoan = loanRepository.save(dueTodayLoan);

        mvc.perform(post("/api/loans/" + dueTodayLoan.getId() + "/renew"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dueDate").value(today.plusDays(7).toString()))
                .andExpect(jsonPath("$.renewCount").value(1));

        mvc.perform(post("/api/loans/9999/renew"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("NOT_FOUND"));

        mvc.perform(post("/api/loans/3/renew"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("ALREADY_RETURNED"));

        mvc.perform(post("/api/loans/2/renew"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("OVERDUE"));
    }

    @Test
    void readerLoansReturnsSortedStatusesFeesFiltersAndHandlesEdgeCases() throws Exception {
        mvc.perform(get("/api/readers/an.nguyen@example.com/loans"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(2)))
                .andExpect(jsonPath("$[0].id").value(2))
                .andExpect(jsonPath("$[0].status").value("OVERDUE"))
                .andExpect(jsonPath("$[0].overdueDays").value(6))
                .andExpect(jsonPath("$[0].lateFee").value(30000))
                .andExpect(jsonPath("$[1].id").value(1))
                .andExpect(jsonPath("$[1].status").value("ACTIVE"))
                .andExpect(jsonPath("$[1].overdueDays").value(0))
                .andExpect(jsonPath("$[1].lateFee").value(0));

        mvc.perform(get("/api/readers/an.nguyen@example.com/loans").param("status", "OVERDUE"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(2));

        mvc.perform(get("/api/readers/binh.tran@example.com/loans").param("status", "RETURNED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].id").value(3))
                .andExpect(jsonPath("$[0].overdueDays").value(4))
                .andExpect(jsonPath("$[0].lateFee").value(20000));

        LocalDate today = LocalDate.now();
        Loan returnedEarly = new Loan();
        returnedEarly.setBook(bookRepository.findById(5L).orElseThrow());
        returnedEarly.setReaderEmail("early@example.com");
        returnedEarly.setBorrowedAt(today.minusDays(10));
        returnedEarly.setDueDate(today.plusDays(4));
        returnedEarly.setReturnedAt(today.minusDays(2));
        loanRepository.save(returnedEarly);

        mvc.perform(get("/api/readers/early@example.com/loans"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].status").value("RETURNED"))
                .andExpect(jsonPath("$[0].overdueDays").value(0))
                .andExpect(jsonPath("$[0].lateFee").value(0));

        mvc.perform(get("/api/readers/nobody@example.com/loans"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));

        mvc.perform(get("/api/readers/an.nguyen@example.com/loans").param("status", "INVALID"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("BAD_REQUEST"));
    }
}
