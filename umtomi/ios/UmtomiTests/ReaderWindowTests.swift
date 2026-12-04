import XCTest
@testable import Umtomi

final class ReaderWindowTests: XCTestCase {
    func testWindowOrderCentersAroundCurrentPageWithForwardBias() {
        let order = AppStore.readerWindowOrder(pageCount: 100, anchor: 20, before: 4, after: 8)
        XCTAssertEqual(order, [20, 21, 19, 22, 18, 23, 17, 24, 16, 25, 26, 27, 28])
    }

    func testWindowOrderClampsAtEdgesAndEmptyGallery() {
        XCTAssertEqual(AppStore.readerWindowOrder(pageCount: 0, anchor: 0), [])
        XCTAssertEqual(AppStore.readerWindowOrder(pageCount: 5, anchor: 0, before: 4, after: 8), [0, 1, 2, 3, 4])
        XCTAssertEqual(AppStore.readerWindowOrder(pageCount: 10, anchor: 9, before: 3, after: 5), [9, 8, 7, 6])
        XCTAssertEqual(AppStore.readerWindowOrder(pageCount: 10, anchor: -4, before: 2, after: 2), [0, 1, 2])
        XCTAssertEqual(AppStore.readerWindowOrder(pageCount: 10, anchor: 99, before: 2, after: 2), [9, 8, 7])
    }
}
